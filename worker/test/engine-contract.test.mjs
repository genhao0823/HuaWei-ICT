import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { chmod, mkdir, mkdtemp, readFile, realpath, rm, stat, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import path from "node:path";
import { test } from "node:test";
import { runTask } from "../src/task.mjs";
import { hash, openWorkspace, validatePolicy } from "../src/workspace.mjs";
import { createEngineAdapter } from "../src/engines/adapter.mjs";
import { createOpenCodeAdapter } from "../src/engines/opencode-adapter.mjs";
import { queryJavaWorkspace } from "../src/java-symbols.mjs";

const engines = ["pi","opencode"];
const baseHash = hash("base\n");

async function fixture(t, engine = "pi") {
  const dir = await mkdtemp(path.join(tmpdir(),"cloide-engine-contract-"));
  t.after(() => rm(dir,{recursive:true,force:true}));
  const repository = path.join(dir,"source");
  await mkdir(repository);
  const git = (...args) => execFileSync("git",["-c","core.autocrlf=false",...args],{
    cwd:repository,encoding:"utf8",windowsHide:true,timeout:5000
  }).trim();
  git("init","-q","--template=","-b","main");
  await Promise.all([
    writeFile(path.join(repository,"notes.txt"),"base\n"),
    writeFile(path.join(repository,"extra.txt"),"extra\n"),
    writeFile(path.join(repository,"private.txt"),"never expose")
  ]);
  git("add",".");
  git("-c","user.name=Engine fixture","-c","user.email=fixture@example.invalid","-c","commit.gpgSign=false","commit","-qm","fixture");
  const baseSha = git("rev-parse","HEAD");
  await writeFile(path.join(repository,"notes.txt"),"developer uncommitted\n");
  return {
    policy:{engine,repository,runDirectory:path.join(dir,"runs"),ref:"refs/heads/main",files:["notes.txt"],
      model:"test-chat",modelUrl:"http://127.0.0.1/v1",modes:["build","guarded","yolo"]},
    task:{type:"start",taskId:randomUUID(),baseSha,prompt:"Update the project note."}
  };
}

async function endpoint(t,handler) {
  let number = 0;
  const server = createServer(async (req,res) => {
    try {
      let body = "";
      for await (const chunk of req) body += chunk;
      await handler(++number,body ? JSON.parse(body) : {},res,req);
    } catch (error) { res.destroy(error); }
  });
  await new Promise((resolve,reject) => { server.once("error",reject);server.listen(0,"127.0.0.1",resolve); });
  t.after(() => new Promise(resolve => { server.close(resolve);server.closeAllConnections(); }));
  return `http://127.0.0.1:${server.address().port}/v1`;
}

function packet(delta,finishReason = null) {
  return "data: "+JSON.stringify({id:"chat-fixture",object:"chat.completion.chunk",model:"test-chat",created:1,
    choices:[{index:0,delta,finish_reason:finishReason}]})+"\n\n";
}

function reply(res,tool,args,text = "Reviewed.") {
  res.writeHead(200,{"Content-Type":"text/event-stream"});
  const delta = tool
    ? {role:"assistant",tool_calls:[{index:0,id:randomUUID(),type:"function",function:{name:tool,arguments:JSON.stringify(args)}}]}
    : {role:"assistant",content:text};
  res.end(packet(delta)+packet({},tool ? "tool_calls" : "stop")+"data: [DONE]\n\n");
}

function fragmentedReply(res,tool,args) {
  const name = tool;
  const input = JSON.stringify(args);
  const cut = Math.max(1,Math.floor(input.length/3));
  res.writeHead(200,{"Content-Type":"text/event-stream"});
  res.end(
    packet({role:"assistant",tool_calls:[{index:0,id:"fragmented-call",type:"function",function:{name:name.slice(0,7),arguments:input.slice(0,cut)}}]})+
    ": split tool arguments\n"+
    packet({tool_calls:[{index:0,function:{name:name.slice(7),arguments:input.slice(cut,cut*2)}}]})+
    packet({tool_calls:[{index:0,function:{arguments:input.slice(cut*2)}}]})+
    packet({},"tool_calls")+"data: [DONE]\n\n"
  );
}

function jsonReply(res,tool,args,text = "Reviewed.") {
  res.writeHead(200,{"Content-Type":"application/json; charset=utf-8"});
  res.end(JSON.stringify({id:"chat-fixture",object:"chat.completion",created:1,model:"test-chat",choices:[{index:0,finish_reason:tool ? "tool_calls" : "stop",
    message:{role:"assistant",content:tool ? null : text,...(tool ? {tool_calls:[{id:randomUUID(),type:"function",function:{name:tool,arguments:JSON.stringify(args)}}]} : {})}}]}));
}

function modelReply(engine,res,tool,args,fragment = false) {
  if (fragment && engine === "opencode") fragmentedReply(res,tool,args);
  else reply(res,tool,args);
}

const taskFile = (policy,task) => path.join(policy.runDirectory,task.taskId,"worktree","notes.txt");
const sessionDirectory = (policy,task) => path.join(policy.runDirectory,task.taskId,"sessions");

for (const engine of engines) {
  test(`${engine}: plan exposes read-only tools and an empty patch`,{timeout:30000},async t => {
    const {policy,task} = await fixture(t,engine);
    policy.javaAnalysis = {java:process.execPath,classpath:[path.join(path.dirname(policy.repository),"unused-analysis.jar")]};
    let offered;
    policy.modelUrl = await endpoint(t,(_n,body,res) => { offered = body.tools.map(tool => tool.function.name).sort();modelReply(engine,res); });
    const events = [];
    const result = await runTask(policy,{...task,plan:true},{token:"fixture",signal:AbortSignal.timeout(20000),emit:event => events.push(event),
      approve:() => assert.fail("plan cannot request writes")});
    assert.deepEqual(offered,["query_java_symbols","query_java_workspace","read_project_file"]);
    assert.equal(result.status,"ready_for_review",JSON.stringify(events));
    assert.equal(await readFile(result.patchPath,"utf8"),"");
    assert.equal(await readFile(taskFile(policy,task),"utf8"),"base\n");
    assert.ok(!events.some(event => event.type === "change"));
  });

  test(`${engine}: build approval binds exact content and rejection leaves the base`,{timeout:45000},async t => {
    for (const allow of [true,false]) {
      const {policy,task} = await fixture(t,engine);
      const offered = [], approvals = [], events = [];
      policy.modelUrl = await endpoint(t,(turn,body,res) => {
        offered.push(body.tools.map(tool => tool.function.name).sort());
        if (turn === 1) modelReply(engine,res,"replace_project_file",{path:"notes.txt",expectedHash:baseHash,content:"changed\n"},true);
        else modelReply(engine,res);
      });
      const result = await runTask(policy,task,{token:"fixture",signal:AbortSignal.timeout(20000),emit:event => events.push(event),
        approve:async proposal => { approvals.push(proposal);return allow; }});
      assert.equal(result.status,"ready_for_review",JSON.stringify(events));
      assert.deepEqual(offered[0],["read_project_file","replace_project_file"]);
      assert.equal(approvals.length,1);
      assert.equal(approvals[0].path,"notes.txt");
      assert.equal(approvals[0].beforeHash,baseHash);
      assert.equal(approvals[0].afterHash,hash("changed\n"));
      assert.equal(approvals[0].content,"changed\n");
      assert.equal(await readFile(path.join(policy.repository,"notes.txt"),"utf8"),"developer uncommitted\n");
      if (allow) {
        assert.equal(await readFile(taskFile(policy,task),"utf8"),"changed\n");
        assert.match(await readFile(result.patchPath,"utf8"),/\+changed/);
        assert.ok(events.some(event => event.type === "change" && event.beforeHash === baseHash && event.afterHash === hash("changed\n") && event.content === "changed\n"));
      } else {
        assert.equal(await readFile(taskFile(policy,task),"utf8"),"base\n");
        assert.equal(await readFile(result.patchPath,"utf8"),"");
        assert.ok(!events.some(event => event.type === "change"));
      }
    }
  });

  test(`${engine}: authorization revocation after approval prevents disk writes`,{timeout:30000},async t => {
    const {policy,task} = await fixture(t,engine);
    policy.modelUrl = await endpoint(t,(turn,_body,res) => {
      if (turn === 1) modelReply(engine,res,"replace_project_file",{path:"notes.txt",expectedHash:baseHash,content:"revoked\n"});
      else modelReply(engine,res);
    });
    let authorizations = 0, approvals = 0;
    const events = [];
    const result = await runTask(policy,task,{token:"fixture",signal:AbortSignal.timeout(20000),emit:event => events.push(event),
      approve:async () => { approvals++;return true; },
      authorize:async () => { if (++authorizations >= 2) throw new Error("authorization revoked"); }});
    assert.equal(result.status,"ready_for_review",JSON.stringify(events));
    assert.equal(authorizations,2);
    assert.equal(approvals,1);
    assert.equal(await readFile(taskFile(policy,task),"utf8"),"base\n");
    assert.equal(await readFile(result.patchPath,"utf8"),"");
    assert.ok(!events.some(event => event.type === "change"));
  });

  test(`${engine}: abort interrupts an active provider stream`,{timeout:30000},async t => {
    const {policy,task} = await fixture(t,engine);
    const control = new AbortController();
    policy.modelUrl = await endpoint(t,(_n,_body,res) => {
      res.writeHead(200,{"Content-Type":"text/event-stream"});
      res.flushHeaders();
      control.abort();
    });
    const result = await runTask(policy,task,{token:"fixture",signal:AbortSignal.any([control.signal,AbortSignal.timeout(20000)]),
      emit:() => {},approve:() => assert.fail()});
    assert.equal(result.status,"cancelled");
    assert.equal(await readFile(result.patchPath,"utf8"),"");
  });

  test(`${engine}: stale expectedHash is returned as a tool error without an edit`,{timeout:30000},async t => {
    const {policy,task} = await fixture(t,engine);
    policy.modelUrl = await endpoint(t,(turn,_body,res) => {
      if (turn === 1) modelReply(engine,res,"replace_project_file",{path:"notes.txt",expectedHash:hash("wrong"),content:"stale\n"});
      else modelReply(engine,res);
    });
    const events = [];
    const result = await runTask(policy,task,{token:"fixture",signal:AbortSignal.timeout(20000),emit:event => events.push(event),
      approve:() => assert.fail("stale writes must not reach approval")});
    assert.equal(result.status,"ready_for_review",JSON.stringify(events));
    assert.equal(await readFile(taskFile(policy,task),"utf8"),"base\n");
    assert.equal(await readFile(result.patchPath,"utf8"),"");
    assert.ok(!events.some(event => event.type === "change"));
  });

  test(`${engine}: resume preserves context and freezes engine, scope and mode`,{timeout:45000},async t => {
    const {policy,task} = await fixture(t,engine);
    const bodies = [];
    policy.modelUrl = await endpoint(t,(_n,body,res) => { bodies.push(body);modelReply(engine,res); });
    const first = await runTask(policy,task,{token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()});
    assert.equal(first.status,"ready_for_review");
    const second = await runTask(policy,{...task,type:"resume",prompt:"Continue the original request."},{
      token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()});
    assert.equal(second.status,"ready_for_review");
    assert.ok(JSON.stringify(bodies[1].messages).includes(task.prompt));
    assert.ok(JSON.stringify(bodies[1].messages).includes("Continue the original request."));
    if (engine === "opencode") {
      const session = path.join(sessionDirectory(policy,task),"opencode-session.jsonl");
      const history = await readFile(session,"utf8");
      assert.ok(history.includes(task.prompt));
      assert.ok(history.includes("Continue the original request."));
      if (process.platform !== "win32") assert.equal((await stat(session)).mode & 0o777,0o600);
    }
    const other = engine === "pi" ? "opencode" : "pi";
    await assert.rejects(runTask({...policy,engine:other},{...task,type:"resume",prompt:"Switch."},{
      token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()}),/scope/);
    await assert.rejects(runTask({...policy,files:["notes.txt","extra.txt"]},{...task,type:"resume",prompt:"Widen."},{
      token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()}),/scope/);
    await assert.rejects(runTask({...policy,javaAnalysis:{java:process.execPath,classpath:[path.join(policy.repository,"analysis.jar")]}},
      {...task,type:"resume",prompt:"Add Java analysis."},{token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()}),/scope/);
    await assert.rejects(runTask(policy,{...task,type:"resume",mode:"yolo",prompt:"Widen."},{
      token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()}),/scope/);
    await writeFile(path.join(sessionDirectory(policy,task),"second-session.jsonl"),"{}\n",{mode:0o600});
    await assert.rejects(runTask(policy,{...task,type:"resume",prompt:"Ambiguous."},{
      token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()}),/ambiguous task session/);
  });

  test(`${engine}: unknown engine fails closed before workspace creation`,{timeout:15000},async t => {
    const {policy,task} = await fixture(t,engine);
    const rogue = {...policy,engine:"unknown"};
    assert.throws(() => validatePolicy(rogue),/unknown coding engine/);
    assert.throws(() => createEngineAdapter(rogue),/unknown coding engine/);
    await assert.rejects(runTask(rogue,task,{token:"fixture",signal:AbortSignal.timeout(5000),emit:() => {},approve:() => assert.fail()}),/unknown coding engine/);
    await assert.rejects(stat(policy.runDirectory),{code:"ENOENT"});
  });
}

test("opencode: non-SSE JSON responses, dynamic tokens and persisted tool history",{timeout:30000},async t => {
  const {policy,task} = await fixture(t,"opencode");
  const credentials = {token:"initial-token"}, seen = [], bodies = [], events = [];
  policy.modelUrl = await endpoint(t,(turn,body,res,req) => {
    seen.push(req.headers.authorization);
    bodies.push(body);
    if (turn === 1) {
      jsonReply(res,"read_project_file",{path:"notes.txt"});
      credentials.token = "refreshed-token";
    } else jsonReply(res,undefined,undefined,"JSON complete");
  });
  const result = await runTask(policy,task,{token:credentials,signal:AbortSignal.timeout(20000),emit:event => events.push(event),approve:() => assert.fail()});
  assert.equal(result.status,"ready_for_review");
  assert.deepEqual(seen,["Bearer initial-token","Bearer refreshed-token"]);
  assert.equal(bodies[0].messages.at(-1).content,task.prompt);
  assert.equal(bodies[1].messages.at(-1).role,"tool");
  assert.ok(bodies[1].messages.at(-1).content.includes(baseHash));
  assert.ok(events.some(event => event.type === "text" && event.text === "JSON complete"));
  const history = await readFile(path.join(sessionDirectory(policy,task),"opencode-session.jsonl"),"utf8");
  assert.ok(history.split("\n").filter(Boolean).some(line => JSON.parse(line).role === "tool"));
});

test("legacy Pi authority resumes without Java permission elevation",{timeout:15000},async t => {
  const {policy,task} = await fixture(t);
  const initial = await openWorkspace(policy,task);
  await initial.release();
  const authorityPath = path.join(initial.dir,"authority.json");
  const authority = JSON.parse(await readFile(authorityPath,"utf8"));
  authority.scope = hash(JSON.stringify([await realpath(policy.repository),policy.ref,[...policy.files].sort(),[],
    policy.modelUrl,policy.model]));
  await writeFile(authorityPath,JSON.stringify(authority),{mode:0o600});
  const legacy = await openWorkspace(policy,{...task,type:"resume"});
  await legacy.release();
  await assert.rejects(openWorkspace({...policy,engine:"opencode"},{...task,type:"resume"}),/scope/);
  await assert.rejects(openWorkspace({...policy,javaAnalysis:{java:process.execPath,classpath:[path.join(policy.repository,"analysis.jar")]}},
    {...task,type:"resume"}),/scope/);
});

test("opencode adapter parses multiblock CRLF and CR-only SSE deterministically",{timeout:5000},async t => {
  const directory = await mkdtemp(path.join(tmpdir(),"cloide-opencode-stream-"));
  t.after(() => rm(directory,{recursive:true,force:true}));
  const originalFetch = globalThis.fetch;
  t.after(() => { globalThis.fetch = originalFetch; });
  const encode = value => new TextEncoder().encode(value);
  const chunk = (delta,finishReason = null) => JSON.stringify({choices:[{delta,finish_reason:finishReason}]});
  const first = `{"id":"event-1",`;
  const second = `"choices":[{"delta":{"role":"assistant","content":"Hello"},"finish_reason":null}]}`;
  const chunks = [
    `data: ${first}\r`,
    `\ndata: ${second}\r\rdata: ${chunk({content:" world"})}\r\r`,
    `data: ${chunk({},"stop")}\r\rdata: [DONE]\r\r`
  ];
  let request;
  globalThis.fetch = async (url,options) => {
    request = {url:String(url),options};
    return new Response(new ReadableStream({start(controller) {
      for (const value of chunks) controller.enqueue(encode(value));
      controller.close();
    }}),{status:200,headers:{"Content-Type":"text/event-stream; charset=utf-8"}});
  };
  const task = {type:"start",taskId:randomUUID(),baseSha:"a".repeat(40),prompt:"Stream the response."};
  const events = [];
  const result = await createOpenCodeAdapter({engine:"opencode",model:"test-chat",modelUrl:"http://127.0.0.1/v1"}).run({
    task,ws:{dir:directory,tree:path.join(directory,"worktree"),patchPath:path.join(directory,"changes.patch")},tools:[],prompt:"System prompt",
    token:"fixture",signal:AbortSignal.timeout(3000),emit:event => events.push(event)
  });
  assert.equal(result.status,"ready_for_review");
  assert.equal(events.filter(event => event.type === "text").map(event => event.text).join(""),"Hello world");
  assert.equal(request.url,"http://127.0.0.1/v1/chat/completions");
  assert.equal(request.options.redirect,"error");
  const history = (await readFile(path.join(directory,"sessions","opencode-session.jsonl"),"utf8")).trim().split("\n").map(JSON.parse);
  assert.equal(history.at(-1).content,"Hello world");
});

test("opencode adapter emits a received delta before cancellation settles",{timeout:5000},async t => {
  const directory = await mkdtemp(path.join(tmpdir(),"cloide-opencode-cancel-"));
  t.after(() => rm(directory,{recursive:true,force:true}));
  const originalFetch = globalThis.fetch;
  t.after(() => { globalThis.fetch = originalFetch; });
  const control = new AbortController(), observed = Promise.withResolvers();
  const deadline = AbortSignal.timeout(2000);
  globalThis.fetch = async (_url,options) => new Response(new ReadableStream({start(stream) {
    const text = JSON.stringify({choices:[{delta:{role:"assistant",content:"visible"},finish_reason:null}]});
    stream.enqueue(new TextEncoder().encode(`data: ${text}\n\n`));
    options.signal.addEventListener("abort",() => stream.error(options.signal.reason),{once:true});
  }}),{status:200,headers:{"Content-Type":"text/event-stream"}});
  const task = {type:"start",taskId:randomUUID(),baseSha:"a".repeat(40),prompt:"Wait for the stream."};
  const events = [];
  const running = createOpenCodeAdapter({engine:"opencode",model:"test-chat",modelUrl:"http://127.0.0.1/v1"}).run({
    task,ws:{dir:directory,tree:path.join(directory,"worktree"),patchPath:path.join(directory,"changes.patch")},tools:[],prompt:"System prompt",
    token:"fixture",signal:AbortSignal.any([control.signal,AbortSignal.timeout(3000)]),emit:event => {
      events.push(event);
      if (event.type === "text") observed.resolve();
    }
  });
  await Promise.race([observed.promise,new Promise((_,reject) => deadline.addEventListener("abort",() => reject(new Error("text delta was not emitted before finish")),{once:true}))]);
  control.abort();
  const result = await running;
  assert.equal(result.status,"cancelled");
  assert.deepEqual(events.filter(event => event.type === "text").map(event => event.text),["visible"]);
});

test("opencode adapter enforces incremental event and fragmented tool byte limits",{timeout:10000},async t => {
  const directory = await mkdtemp(path.join(tmpdir(),"cloide-opencode-limits-"));
  t.after(() => rm(directory,{recursive:true,force:true}));
  const originalFetch = globalThis.fetch;
  t.after(() => { globalThis.fetch = originalFetch; });
  for (const mode of ["event","arguments"]) {
    globalThis.fetch = async () => new Response(new ReadableStream({start(stream) {
      for (let index = 0; index < 5000; index++) {
        const value = mode === "event" ? `data: ${"x".repeat(1024)}\r\n` : `data: ${JSON.stringify({choices:[{delta:{tool_calls:[{index:0,function:{arguments:"a".repeat(1024)}}]},finish_reason:null}]})}\r\n\r\n`;
        stream.enqueue(new TextEncoder().encode(value));
      }
    }}),{status:200,headers:{"Content-Type":"text/event-stream"}});
    const task = {type:"start",taskId:randomUUID(),baseSha:"a".repeat(40),prompt:"Bounded stream."};
    const result = await createOpenCodeAdapter({engine:"opencode",model:"test-chat",modelUrl:"http://127.0.0.1/v1"}).run({
      task,ws:{dir:path.join(directory,mode),tree:path.join(directory,mode,"worktree"),patchPath:path.join(directory,mode,"changes.patch")},
      tools:[],prompt:"System prompt",token:"fixture",signal:AbortSignal.timeout(3000),emit:() => {}
    });
    assert.equal(result.status,"failed",mode);
    assert.equal(result.turns,0,mode);
  }
});

test("opencode: the twelfth tool-call turn exhausts the budget without running it",{timeout:30000},async t => {
  const {policy,task} = await fixture(t,"opencode");
  let requests = 0, exhausting = true;
  policy.modelUrl = await endpoint(t,(_n,_body,res) => {
    requests++;
    if (exhausting) reply(res,"read_project_file",{path:"notes.txt"});
    else reply(res);
  });
  let reads = 0;
  const result = await runTask(policy,task,{token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail(),
    authorize:async () => { reads++; }});
  assert.equal(result.status,"failed");
  assert.equal(result.turns,12);
  assert.equal(requests,12);
  assert.equal(reads,11);
  assert.equal(await readFile(result.patchPath,"utf8"),"");
  const history = (await readFile(path.join(sessionDirectory(policy,task),"opencode-session.jsonl"),"utf8")).trim().split("\n").map(JSON.parse);
  assert.equal(history.at(-2).role,"assistant");
  assert.equal(history.at(-1).role,"tool");
  assert.ok(history.at(-1).content.includes("budget exhausted"));
  exhausting = false;
  const resumed = await runTask(policy,{...task,type:"resume",prompt:"Review the exhausted session."},{
    token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()});
  assert.equal(resumed.status,"ready_for_review");
  assert.equal(requests,13);
});

test("opencode: truncated text and an unfinished SSE stream are failures",{timeout:30000},async t => {
  for (const truncated of [true,false]) {
    const {policy,task} = await fixture(t,"opencode");
    policy.modelUrl = await endpoint(t,(_n,_body,res) => {
      res.writeHead(200,{"Content-Type":"text/event-stream"});
      res.end(truncated ? packet({role:"assistant",content:"partial"},"length") : packet({role:"assistant",content:"partial"}));
    });
    const result = await runTask(policy,task,{token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()});
    assert.equal(result.status,"failed");
    assert.equal(result.turns,0);
    assert.equal(await readFile(result.patchPath,"utf8"),"");
  }
});

test("opencode: HTTP failures and redirects return failed without retrying redirected credentials",{timeout:30000},async t => {
  for (const status of [503,302]) {
    const {policy,task} = await fixture(t,"opencode");
    let requests = 0;
    policy.modelUrl = await endpoint(t,(_n,_body,res) => {
      requests++;
      res.writeHead(status,status === 302 ? {Location:"http://127.0.0.1/other"} : {"Content-Type":"application/json"});
      res.end(status === 302 ? "" : "{}");
    });
    const result = await runTask(policy,task,{token:"secret",signal:AbortSignal.timeout(20000),emit:() => {},approve:() => assert.fail()});
    assert.equal(result.status,"failed");
    assert.equal(result.turns,0);
    assert.equal(requests,1);
  }
});

test("opencode: unknown tools and invalid arguments never bypass the controlled tool layer",{timeout:30000},async t => {
  const {policy,task} = await fixture(t,"opencode");
  let secondBody;
  policy.modelUrl = await endpoint(t,(turn,body,res) => {
    if (turn === 1) {
      res.writeHead(200,{"Content-Type":"text/event-stream"});
      const calls = [
        {index:0,id:"unknown",type:"function",function:{name:"unrestricted_write",arguments:"{}"}},
        {index:1,id:"invalid",type:"function",function:{name:"replace_project_file",arguments:JSON.stringify({path:"notes.txt",expectedHash:baseHash,content:"bad\n",extra:true})}}
      ];
      res.end(packet({role:"assistant",tool_calls:calls})+packet({},"tool_calls")+"data: [DONE]\n\n");
    } else { secondBody = body;reply(res); }
  });
  let approvals = 0;
  const result = await runTask(policy,task,{token:"fixture",signal:AbortSignal.timeout(20000),emit:() => {},approve:async () => { approvals++;return true; }});
  assert.equal(result.status,"ready_for_review");
  assert.equal(approvals,0);
  const toolMessages = secondBody.messages.filter(message => message.role === "tool");
  assert.equal(toolMessages.length,2);
  assert.ok(toolMessages.some(message => message.content.includes("not allowed")));
  assert.ok(toolMessages.some(message => message.content.includes("schema")));
  assert.equal(await readFile(taskFile(policy,task),"utf8"),"base\n");
  assert.equal(await readFile(result.patchPath,"utf8"),"");
});

async function javaStub(t,response) {
  const dir = await mkdtemp(path.join(tmpdir(),"cloide-java-stub-"));
  t.after(() => rm(dir,{recursive:true,force:true}));
  const script = path.join(dir,"stub.mjs");
  const responseFile = path.join(dir,"response.json");
  const argumentFile = path.join(dir,"arguments.json");
  await writeFile(responseFile,JSON.stringify(response));
  await writeFile(script,`import { readFile, writeFile } from "node:fs/promises";\n`+
    `const args = process.argv.slice(2);\n`+
    `await writeFile(${JSON.stringify(argumentFile)},JSON.stringify(args));\n`+
    `process.stdout.write(await readFile(${JSON.stringify(responseFile)},"utf8"));\n`);
  const executable = path.join(dir,process.platform === "win32" ? "java-stub.cmd" : "java-stub");
  if (process.platform === "win32") {
    await writeFile(executable,`@echo off\r\n"${process.execPath}" "${script}" %*\r\n`);
  } else {
    await writeFile(executable,`#!/bin/sh\nexec "${process.execPath}" "${script}" "$@"\n`,{mode:0o700});
    await chmod(executable,0o700);
  }
  return {dir,executable,argumentFile,responseFile,classpath:[path.join(dir,"classes")]};
}

function workspaceFixture(policy,contents) {
  return {tree:path.resolve(path.join(tmpdir(),"cloide-analysis-worktree")),read:async file => {
    if (!policy.files.includes(file)) throw new Error("outside policy");
    if (!Object.hasOwn(contents,file)) return {hash:"missing",content:null};
    const bytes = Buffer.from(contents[file],"utf8");
    return {hash:hash(bytes),content:new TextDecoder("utf-8",{fatal:true}).decode(bytes)};
  }};
}

function javaResponse(baseSha,symbols = [],dependencies = []) {
  return {commitSha:baseSha,sourceRoots:["orders/src/main/java","shared/src/main/java"],symbols,dependencies};
}

const stubTest = (name,options,fn) => test(name,{...options,skip:process.platform === "win32" ? "execFile cannot directly execute a .cmd without adding shell execution to production" : false},fn);

stubTest("queryJavaWorkspace constructs bounded arguments and redacts dependencies outside policy",{timeout:15000},async t => {
  const baseSha = "a".repeat(40);
  const allowedSource = "\uFEFFpackage orders; public class Order {}\n";
  const dependencySource = "package shared; public class Money {}\n";
  const policy = {files:["orders/src/main/java/orders/Order.java","shared/src/main/java/shared/Money.java"]};
  const contents = Object.fromEntries(policy.files.map((file,index) => [file,index ? dependencySource : allowedSource]));
  const response = javaResponse(baseSha,[{kind:"class",name:"orders.Order",file:policy.files[0],line:1,sourceSha256:hash(allowedSource),debugFile:"/private/debug.java",source:"private source"}],[
    {relation:"field",name:"shared.Money",file:policy.files[1],line:1,sourceSha256:hash(dependencySource),external:false,debugFile:"/private/dependency.java"},
    {relation:"import",name:"secret.Internal",file:"secret/Internal.java",line:9,sourceSha256:"f".repeat(64),external:false},
    {relation:"return",name:"java.util.List",file:"should-not-leak.jar",line:2,sourceSha256:"e".repeat(64),external:true}
  ]);
  const stub = await javaStub(t,response);
  const config = {java:stub.executable,classpath:stub.classpath};
  const ws = workspaceFixture(policy,contents);
  const result = await queryJavaWorkspace(config,ws,policy,{symbol:"orders.Order",baseSha,sourceRoots:["orders/src/main/java"]},AbortSignal.timeout(5000));
  const args = JSON.parse(await readFile(stub.argumentFile,"utf8"));
  assert.deepEqual(args.slice(0,2),["-Xmx384m","-Djava.awt.headless=true"]);
  assert.deepEqual(args.slice(args.indexOf("org.cloide.analysis.Symbols")+1),["--workspace",ws.tree,"orders.Order","--commit",baseSha,"--deps","orders/src/main/java"]);
  assert.equal(result.symbols.length,1);
  assert.equal(result.dependencies[0].file,policy.files[1]);
  assert.deepEqual(result.dependencies[1],{relation:"import",name:"secret.Internal",file:null,line:null,sourceSha256:null,external:true,outsidePolicy:true});
  assert.deepEqual(result.dependencies[2],{relation:"return",name:"java.util.List",file:null,line:null,sourceSha256:null,external:true});
  assert.ok(!JSON.stringify(result).includes("secret/Internal.java"));
  assert.ok(!JSON.stringify(result).includes("should-not-leak.jar"));
  assert.ok(!JSON.stringify(result).includes("f".repeat(64)));
  assert.ok(!JSON.stringify(result).includes("debugFile"));
  assert.ok(!JSON.stringify(result).includes("private source"));
});

stubTest("queryJavaWorkspace rejects commit, whitelist and live digest mismatches",{timeout:15000},async t => {
  const baseSha = "b".repeat(40), file = "orders/src/main/java/orders/Order.java";
  const policy = {files:[file]}, source = "class Order {}\n", ws = workspaceFixture(policy,{[file]:source});
  const symbol = {kind:"class",name:"orders.Order",file,line:1,sourceSha256:hash(source)};
  for (const [name,response,expected] of [
    ["commit",javaResponse("c".repeat(40),[symbol]),/requested commit/],
    ["symbol",javaResponse(baseSha,[{...symbol,file:"../private.java"}]),/outside project policy/],
    ["symbol digest",javaResponse(baseSha,[{...symbol,sourceSha256:"0".repeat(64)}]),/current source/],
    ["dependency digest",javaResponse(baseSha,[],[{relation:"field",name:"orders.Order",file,line:1,sourceSha256:"0".repeat(64),external:false}]),/current source/]
  ]) {
    await t.test(name,async t => {
      const stub = await javaStub(t,response);
      await assert.rejects(queryJavaWorkspace({java:stub.executable,classpath:stub.classpath},ws,policy,{symbol:"orders.Order",baseSha},AbortSignal.timeout(5000)),expected);
    });
  }
});

test("queryJavaWorkspace validates inputs before spawning any executable",async () => {
  const baseSha = "a".repeat(40), policy = {files:["Order.java"]}, ws = workspaceFixture(policy,{"Order.java":"class Order {}\n"});
  const validConfig = {java:path.resolve("java"),classpath:[path.resolve("analysis.jar")]};
  const valid = {symbol:"orders.Order",baseSha};
  for (const [config,options] of [
    [{...validConfig,java:"java"},valid],
    [{...validConfig,classpath:[]},valid],
    [{...validConfig,classpath:["relative.jar"]},valid],
    [validConfig,{...valid,symbol:"orders..Order"}],
    [validConfig,{...valid,baseSha:"A".repeat(40)}],
    [validConfig,{...valid,sourceRoots:["../shared/src/main/java"]}],
    [validConfig,{...valid,sourceRoots:["/shared/src/main/java"]}],
    [validConfig,{...valid,sourceRoots:["shared\\src\\main\\java"]}],
    [validConfig,{...valid,sourceRoots:["shared/src/\u0001/java"]}],
    [validConfig,{...valid,includeDeps:"yes"}]
  ]) await assert.rejects(queryJavaWorkspace(config,ws,policy,options,AbortSignal.timeout(1000)));
});
