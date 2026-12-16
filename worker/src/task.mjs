import { queryJava, queryJavaWorkspace } from "./java-symbols.mjs";
import { randomUUID } from "node:crypto";
import { createEngineAdapter } from "./engines/adapter.mjs";
import { hash, maxFileBytes, openWorkspace, validatePolicy } from "./workspace.mjs";

function objectSchema(properties) {
  return {type:"object",properties,required:Object.keys(properties),additionalProperties:false};
}
const toolResult = value => ({content:[{type:"text",text:JSON.stringify(value)}],details:{}});

export async function runTask(policy,task,{token,signal,emit,approve,authorize = async () => {}}) {
  validatePolicy(policy);
  const mode = task.mode ?? "build";
  if (!(policy.modes ?? ["build"]).includes(mode) || (task.plan !== undefined && typeof task.plan !== "boolean") ||
      typeof task.prompt !== "string" || !task.prompt.trim() || Buffer.byteLength(task.prompt) > 32768) {
    throw new Error("task mode or prompt is outside local policy");
  }
  const tokenValue = typeof token === "string" ? token : token?.token;
  if (!tokenValue) throw new Error("missing task-scoped model token");
  signal.throwIfAborted();
  const ws = await openWorkspace(policy,task);
  try {
    return await runSession(policy,task,mode,ws,{token,signal,emit,approve,authorize});
  } finally {
    await ws.release();
  }
}

async function runSession(policy,task,mode,ws,{token,signal,emit,approve,authorize}) {
  emit({type:"started",taskId:task.taskId,baseSha:task.baseSha,mode,plan:!!task.plan});
  const pathSchema = {type:"string",enum:policy.files};
  const tools = [{
    name:"read_project_file",label:"读取项目文件",
    description:"Read one UTF-8 project file and its exact SHA-256 hash. Missing files have hash missing.",
    parameters:objectSchema({path:pathSchema}),
    execute:async (_id,args) => { await authorize();return toolResult(await ws.read(args.path)); }
  }];
  if (policy.javaAnalysis) {
    tools.push({
      name:"query_java_symbols",label:"查询 Java 符号",
      description:"Find a qualified Java class or Class#method in one allowed file and return source lines and digest.",
      parameters:objectSchema({path:pathSchema,symbol:{type:"string"}}),
      execute:async (_id,args,toolSignal) => {
        await authorize();
        const hits = await queryJava(policy.javaAnalysis,args.path,args.symbol,await ws.read(args.path),toolSignal ?? signal);
        await authorize();
        return toolResult(hits);
      }
    });
    tools.push({
      name:"query_java_workspace",label:"查询 Java 工作区",
      description:"Find a class or method across the task workspace; dependency paths outside policy are redacted.",
      parameters:{
        type:"object",
        properties:{
          symbol:{type:"string"},baseSha:{type:"string",enum:[task.baseSha]},
          includeDeps:{type:"boolean"},sourceRoots:{type:"array",items:{type:"string"},maxItems:32,uniqueItems:true}
        },
        required:["symbol","baseSha"],additionalProperties:false
      },
      execute:async (_id,args,toolSignal) => {
        await authorize();
        if (args.baseSha !== task.baseSha) throw new Error("Java workspace query must use the task baseSha");
        const hits = await queryJavaWorkspace(policy.javaAnalysis,ws,policy,{
          symbol:args.symbol,baseSha:args.baseSha,
          includeDeps:args.includeDeps === undefined ? true : args.includeDeps,sourceRoots:args.sourceRoots
        },toolSignal ?? signal);
        await authorize();
        return toolResult(hits);
      }
    });
  }
  // 两个引擎共用这条串行写队列。批准前后均检查任务授权，
  // 最终落盘仍由 workspace 按 expectedHash 再防一次陈旧写入。
  let pendingWrite = Promise.resolve();
  if (!task.plan) tools.push({
    name:"replace_project_file",label:"修改项目文件",
    description:"Replace one permitted file; provide the hash returned by the latest read.",
    parameters:objectSchema({path:pathSchema,expectedHash:{type:"string"},content:{type:"string"}}),
    execute:(_id,args,toolSignal) => {
      const current = pendingWrite.then(async () => {
        signal.throwIfAborted();
        await authorize();
        const before = await ws.read(args.path);
        if (before.hash !== args.expectedHash) throw new Error("stale file digest");
        if (typeof args.content !== "string" || Buffer.byteLength(args.content) > maxFileBytes) throw new Error("replacement too large");
        const nextHash = hash(args.content);
        if (mode === "build" || (policy.confirmFiles ?? []).includes(args.path)) {
          const proposal = {
            type:"approval",approvalId:randomUUID(),taskId:task.taskId,baseSha:task.baseSha,
            path:args.path,beforeHash:before.hash,afterHash:nextHash,content:args.content
          };
          if (!await approve(proposal,toolSignal ? AbortSignal.any([signal,toolSignal]) : signal)) throw new Error("edit declined");
        }
        signal.throwIfAborted();
        toolSignal?.throwIfAborted();
        await authorize();
        const newHash = await ws.write(args.path,args.expectedHash,args.content);
        emit({type:"change",path:args.path,beforeHash:before.hash,afterHash:newHash,content:args.content});
        return toolResult({hash:newHash});
      });
      pendingWrite = current.catch(() => {});
      return current;
    }
  });
  const prompt = `You are working in an isolated project task. Available files: ${JSON.stringify(policy.files)}. ` +
    (task.plan ? "Read files and propose a plan." : "Read before edits. Use only the provided project tools.") +
    " Report changes accurately; tests and deployment are separate platform jobs.";
  const adapter = createEngineAdapter(policy);
  return adapter.run({task,mode,ws,tools,prompt,token,signal,emit});
}
