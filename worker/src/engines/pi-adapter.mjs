import path from "node:path";
import { mkdir, readdir } from "node:fs/promises";
import {
  createAgentSession, createExtensionRuntime, ModelRuntime,
  SessionManager, SettingsManager
} from "@earendil-works/pi-coding-agent";

function managedResources(prompt) {
  const runtime = createExtensionRuntime();
  return {
    getExtensions: () => ({ extensions: [], errors: [], runtime }),
    getSkills: () => ({ skills: [], diagnostics: [] }),
    getPrompts: () => ({ prompts: [], diagnostics: [] }),
    getThemes: () => ({ themes: [], diagnostics: [] }),
    getAgentsFiles: () => ({ agentsFiles: [] }),
    getSystemPrompt: () => prompt,
    getSystemPromptSource: () => undefined,
    getAppendSystemPrompt: () => [],
    getAppendSystemPromptSources: () => [],
    extendResources() {}, async reload() {}
  };
}

export function createPiAdapter(policy) {
  return {
    name: "pi",
    async run({task,ws,tools,prompt,token,signal,emit}) {
      const runtime = await ModelRuntime.create({
        authPath:path.join(ws.dir,"pi-auth.json"),modelsPath:null,allowModelNetwork:false,refreshOnCreate:false,signal
      });
      runtime.registerProvider("enterprise",{
        api:"openai-completions",baseUrl:policy.modelUrl,
        apiKey:"CLOIDE_MODEL_TOKEN",models:[{
          id:policy.model,name:policy.model,reasoning:false,input:["text"],
          cost:{input:0,output:0,cacheRead:0,cacheWrite:0},contextWindow:32000,maxTokens:4096
        }]
      });
      const current = () => (typeof token === "string" ? token : token.token);
      await runtime.setRuntimeApiKey("enterprise",current());
      if (token && typeof token === "object") token.refresh = () => runtime.setRuntimeApiKey("enterprise",current());
      const sessions = path.join(ws.dir,"sessions");
      await mkdir(sessions,{recursive:true,mode:0o700});
      const existing = (await readdir(sessions)).filter(name => name.endsWith(".jsonl"));
      if (existing.length > 1) throw new Error("ambiguous task session");
      const sessionManager = existing.length && task.type === "resume"
        ? SessionManager.open(path.join(sessions,existing[0]),sessions,ws.tree)
        : SessionManager.create(ws.tree,sessions);
      const {session} = await createAgentSession({
        cwd:ws.tree,agentDir:path.join(ws.dir,"pi"),modelRuntime:runtime,
        model:runtime.getModel("enterprise",policy.model),thinkingLevel:"off",
        customTools:tools,tools:tools.map(tool => tool.name),resourceLoader:managedResources(prompt),
        sessionManager,
        settingsManager:SettingsManager.inMemory({compaction:{enabled:false},retry:{enabled:false}})
      });
      let turns = 0;
      let stopped = false;
      let budgetExhausted = false;
      let providerFailed = false;
      const cancel = () => { void session.abort(); };
      const unsubscribe = session.subscribe(event => {
        if (event.type === "message_update" && event.assistantMessageEvent.type === "text_delta") {
          emit({type:"text",text:event.assistantMessageEvent.delta});
        }
        if (event.type === "message_end" && event.message.role === "assistant") {
          if (event.message.stopReason === "error") providerFailed = true;
          if (++turns >= 12 && event.message.stopReason === "toolUse") { budgetExhausted = true;cancel(); }
        }
        if (event.type === "agent_settled") stopped = event.aborted;
      });
      signal.addEventListener("abort",cancel,{once:true});
      try {
        signal.throwIfAborted();
        await session.prompt(task.prompt,{expandPromptTemplates:false});
        const status = providerFailed || budgetExhausted ? "failed" : signal.aborted || stopped ? "cancelled" : "ready_for_review";
        return {type:"finished",status,baseSha:task.baseSha,patchPath:ws.patchPath,turns};
      } finally {
        signal.removeEventListener("abort",cancel);
        unsubscribe();
        session.dispose();
      }
    }
  };
}
