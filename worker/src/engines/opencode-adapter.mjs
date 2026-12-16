import { appendFile, mkdir, readFile, readdir, writeFile } from "node:fs/promises";
import path from "node:path";

const sessionName = "opencode-session.jsonl";
const maxHistoryBytes = 4 * 1024 * 1024;
const maxEventBytes = 4 * 1024 * 1024;
const maxContentBytes = 1024 * 1024;
const maxToolBytes = 4 * 1024 * 1024;
const toolResultText = result => Array.isArray(result?.content)
  ? result.content.filter(item => item?.type === "text").map(item => item.text).join("\n")
  : typeof result === "string" ? result : JSON.stringify(result ?? null);

function schemaAllows(schema, value) {
  if (!schema || typeof schema !== "object") return true;
  if (schema.enum && !schema.enum.includes(value)) return false;
  if (schema.const !== undefined && value !== schema.const) return false;
  if (schema.type === "object") {
    if (!value || typeof value !== "object" || Array.isArray(value)) return false;
    if ((schema.required ?? []).some(key => !Object.hasOwn(value,key))) return false;
    if (schema.additionalProperties === false && Object.keys(value).some(key => !Object.hasOwn(schema.properties ?? {},key))) return false;
    return Object.entries(value).every(([key,item]) => schemaAllows(schema.properties?.[key],item));
  }
  if (schema.type === "array") return Array.isArray(value) && value.every(item => schemaAllows(schema.items,item));
  if (schema.type === "string") return typeof value === "string";
  if (schema.type === "boolean") return typeof value === "boolean";
  if (schema.type === "integer") return Number.isInteger(value);
  if (schema.type === "number") return typeof value === "number" && Number.isFinite(value);
  return true;
}

function toolError(message) {
  return JSON.stringify({error:String(message).slice(0,1000)});
}

async function loadMessages(file) {
  const content = await readFile(file,"utf8");
  if (Buffer.byteLength(content) > maxHistoryBytes) throw new Error("task session is too large");
  if (!content.trim()) return [];
  const messages = content.split(/\r?\n/).filter(Boolean).map(line => {
    const message = JSON.parse(line);
    if (!message || !["system","user","assistant","tool"].includes(message.role)) throw new Error("invalid task session");
    return message;
  });
  for (let index = 0; index < messages.length; index++) {
    const message = messages[index];
    if (message.role !== "assistant" || !message.tool_calls?.length) continue;
    const calls = message.tool_calls;
    const pending = new Set(calls.map(call => call.id));
    if (pending.size !== calls.length || pending.has(undefined)) throw new Error("invalid task session");
    for (let offset = 0; offset < calls.length; offset++) {
      const reply = messages[index + offset + 1];
      if (reply?.role !== "tool" || !pending.delete(reply.tool_call_id)) throw new Error("invalid task session");
    }
    if (pending.size) throw new Error("invalid task session");
    index += calls.length;
  }
  return messages;
}

async function openSession(ws, task) {
  const directory = path.join(ws.dir,"sessions");
  await mkdir(directory,{recursive:true,mode:0o700});
  const files = (await readdir(directory)).filter(file => file.endsWith(".jsonl"));
  if (files.length > 1 || (files.length === 1 && files[0] !== sessionName)) throw new Error("ambiguous task session");
  const file = path.join(directory,sessionName);
  if (files.length === 1) {
    if (task.type !== "resume") throw new Error("ambiguous task session");
    return {file,messages:await loadMessages(file)};
  }
  await writeFile(file,"",{flag:"wx",mode:0o600});
  return {file,messages:[]};
}

function parseSseEvent(data, state, emit) {
  if (!data.trim() || data.trim() === "[DONE]") { state.done = data.trim() === "[DONE]";return; }
  let packet;
  try { packet = JSON.parse(data); } catch { throw new Error("invalid model stream event"); }
  if (packet.error) throw new Error("model stream returned an error");
  const choice = packet.choices?.[0];
  const delta = choice?.delta;
  if (choice?.finish_reason !== null && choice?.finish_reason !== undefined) {
    if (!["stop","tool_calls"].includes(choice.finish_reason)) throw new Error("model response was truncated");
    state.finishReason = choice.finish_reason;
  }
  if (!delta || typeof delta !== "object") return;
  if (typeof delta.content === "string" && delta.content) {
    state.contentBytes += Buffer.byteLength(delta.content);
    if (state.contentBytes > maxContentBytes) throw new Error("model response is too large");
    state.content += delta.content;
    emit({type:"text",text:delta.content});
  }
  for (const call of delta.tool_calls ?? []) {
    if (!Number.isInteger(call.index) || call.index < 0 || call.index > 64 || typeof call.function !== "object") {
      throw new Error("invalid streamed tool call");
    }
    const current = state.calls.get(call.index) ?? {id:"",type:"function",function:{name:"",arguments:""}};
    if (typeof call.id === "string") current.id += call.id;
    if (typeof call.function.name === "string") current.function.name += call.function.name;
    if (typeof call.function.arguments === "string") current.function.arguments += call.function.arguments;
    state.toolBytes += Buffer.byteLength(call.id ?? "") + Buffer.byteLength(call.function.name ?? "") +
      Buffer.byteLength(call.function.arguments ?? "");
    if (state.toolBytes > maxToolBytes) throw new Error("model tool arguments are too large");
    state.calls.set(call.index,current);
    if (state.calls.size > 64) throw new Error("too many tool calls");
  }
}

async function readEventStream(response, signal, emit) {
  if (!response.body) throw new Error("model stream has no body");
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  const state = {content:"",contentBytes:0,calls:new Map(),toolBytes:0,done:false,finishReason:null};
  let buffer = "", data = [], pendingDataBytes = 0, completed = false;
  const processEvent = () => {
    if (!data.length) return;
    signal.throwIfAborted();
    parseSseEvent(data.join("\n"),state,emit);
    data = [];
    pendingDataBytes = 0;
  };
  const processLines = endOfStream => {
    let newline;
    while ((newline = buffer.search(/\r\n|\n|\r/)) >= 0) {
      // CRLF 可能正好在两个网络块之间，不能把末尾的 CR 提前当成完整换行。
      if (!endOfStream && buffer[newline] === "\r" && newline === buffer.length - 1) return;
      const line = buffer.slice(0,newline);
      const separatorLength = buffer.startsWith("\r\n",newline) ? 2 : 1;
      buffer = buffer.slice(newline + separatorLength);
      if (!line) processEvent();
      else if (line.startsWith("data:")) {
        const value = line.slice(5).trimStart();
        pendingDataBytes += Buffer.byteLength(value) + 1;
        if (pendingDataBytes > maxEventBytes) throw new Error("model stream event is too large");
        data.push(value);
      }
    }
  };
  try {
    while (!state.done) {
      const {done,value} = await reader.read();
      if (done) break;
      buffer += decoder.decode(value,{stream:true});
      if (buffer.length > 4 * 1024 * 1024) throw new Error("model stream event is too large");
      processLines(false);
    }
    buffer += decoder.decode();
    processLines(true);
    if (buffer.startsWith("data:")) {
      const value = buffer.slice(5).trimStart();
      pendingDataBytes += Buffer.byteLength(value) + 1;
      if (pendingDataBytes > maxEventBytes) throw new Error("model stream event is too large");
      data.push(value);
    }
    processEvent();
    if (!state.finishReason || (state.finishReason === "tool_calls") !== (state.calls.size > 0)) {
      throw new Error("model stream ended before completion");
    }
    completed = true;
  } finally {
    if (!completed || signal.aborted) await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
  return state;
}

async function requestCompletion(policy, messages, tools, token, signal, emit) {
  const endpoint = new URL("chat/completions",policy.modelUrl.replace(/\/?$/,"/"));
  const credential = typeof token === "string" ? token : token.token;
  const response = await fetch(endpoint,{
    method:"POST",redirect:"error",signal,
    headers:{"Content-Type":"application/json","Accept":"text/event-stream, application/json","Authorization":"Bearer "+credential},
    body:JSON.stringify({model:policy.model,messages,tools:tools.map(tool => ({
      type:"function",function:{name:tool.name,description:tool.description,parameters:tool.parameters}
    })),stream:true,stream_options:{include_usage:true},max_tokens:4096})
  });
  if (!response.ok) { await response.body?.cancel().catch(() => {});throw new Error("model endpoint returned an error"); }
  const contentType = response.headers.get("content-type")?.toLowerCase() ?? "";
  if (contentType.startsWith("text/event-stream")) {
    const streamed = await readEventStream(response,signal,emit);
    return {message:{role:"assistant",content:streamed.content || null,
      ...(streamed.calls.size ? {tool_calls:[...streamed.calls.entries()].sort((a,b) => a[0]-b[0]).map(([,call]) => call)} : {})}};
  }
  if (!contentType.startsWith("application/json")) { await response.body?.cancel().catch(() => {});throw new Error("unsupported model response"); }
  const packet = await response.json();
  const choice = packet.choices?.[0];
  if (!["stop","tool_calls"].includes(choice?.finish_reason)) throw new Error("model response was truncated");
  const message = choice.message;
  if (!message || message.role !== "assistant" || !(message.content === null || typeof message.content === "string") ||
      (message.tool_calls !== undefined && !Array.isArray(message.tool_calls)) ||
      (choice.finish_reason === "tool_calls") !== (message.tool_calls?.length > 0)) throw new Error("invalid model response");
  signal.throwIfAborted();
  if (message.content) emit({type:"text",text:message.content});
  return {message:{role:"assistant",content:message.content ?? null,...(message.tool_calls?.length ? {tool_calls:message.tool_calls} : {})}};
}

async function executeCall(call, tools, signal) {
  const id = typeof call?.id === "string" && call.id ? call.id : "invalid-tool-call";
  const name = call?.function?.name;
  let output;
  const tool = tools.find(candidate => candidate.name === name);
  if (!tool) output = toolError("tool is not allowed");
  else {
    let args;
    try {
      args = JSON.parse(call?.function?.arguments || "{}");
      if (!schemaAllows(tool.parameters,args)) throw new Error("tool arguments do not match the schema");
      output = toolResultText(await tool.execute(id,args,signal));
    } catch (error) { output = toolError(error?.message ?? "tool execution failed"); }
  }
  return {role:"tool",tool_call_id:id,name:name ?? "",content:output};
}

function normalizeAssistant(message, turn) {
  if (!message.tool_calls?.length) return message;
  const ids = new Set();
  const calls = message.tool_calls.map((call,index) => {
    let id = typeof call?.id === "string" && call.id ? call.id : `call-${turn}-${index}`;
    for (let suffix = 0; ids.has(id); suffix++) id = `${id}-${suffix}`;
    ids.add(id);
    return {id,type:"function",function:{
      name:typeof call?.function?.name === "string" ? call.function.name : "",
      arguments:typeof call?.function?.arguments === "string" ? call.function.arguments : ""
    }};
  });
  return {role:"assistant",content:message.content ?? null,tool_calls:calls};
}

export function createOpenCodeAdapter(policy) {
  return {
    name:"opencode",
    async run({task,ws,tools,prompt,token,signal,emit}) {
      const session = await openSession(ws,task);
      const {file,messages} = session;
      const append = async message => { messages.push(message);await appendFile(file,JSON.stringify(message)+"\n",{mode:0o600}); };
      if (!messages.length) await append({role:"system",content:prompt});
      let turns = 0;
      try {
        signal.throwIfAborted();
        await append({role:"user",content:task.prompt});
        while (turns < 12) {
          if (signal.aborted) return {type:"finished",status:"cancelled",baseSha:task.baseSha,patchPath:ws.patchPath,turns};
          const completion = await requestCompletion(policy,messages,tools,token,signal,emit);
          const message = normalizeAssistant(completion.message,turns + 1);
          signal.throwIfAborted();
          if ((message.tool_calls?.length ?? 0) > 64) throw new Error("too many tool calls");
          await append(message);
          turns++;
          if (!message.tool_calls?.length) {
            return {type:"finished",status:signal.aborted ? "cancelled" : "ready_for_review",baseSha:task.baseSha,patchPath:ws.patchPath,turns};
          }
          if (turns >= 12) {
            for (const call of message.tool_calls) await append({
              role:"tool",tool_call_id:call.id,name:call.function.name,content:toolError("tool call budget exhausted")
            });
            return {type:"finished",status:"failed",baseSha:task.baseSha,patchPath:ws.patchPath,turns};
          }
          const results = await Promise.all(message.tool_calls.map(call => executeCall(call,tools,signal)));
          for (const result of results) await append(result);
          if (signal.aborted) return {type:"finished",status:"cancelled",baseSha:task.baseSha,patchPath:ws.patchPath,turns};
        }
        return {type:"finished",status:"failed",baseSha:task.baseSha,patchPath:ws.patchPath,turns};
      } catch {
        return {type:"finished",status:signal.aborted ? "cancelled" : "failed",baseSha:task.baseSha,patchPath:ws.patchPath,turns};
      }
    }
  };
}
