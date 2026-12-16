import { execFile } from "node:child_process";
import { tmpdir } from "node:os";
import path from "node:path";

const legacySymbolPattern = /^[A-Za-z_$][A-Za-z0-9_$.]{0,500}(#[A-Za-z_$][A-Za-z0-9_$]{0,140})?$/;
const symbolPattern = /^[A-Za-z_$][A-Za-z0-9_$]*(?:\.[A-Za-z_$][A-Za-z0-9_$]*)*(?:#[A-Za-z_$][A-Za-z0-9_$]*)?$/;
function validWorkspaceSymbol(symbol) {
  if (typeof symbol !== "string" || !symbolPattern.test(symbol)) return false;
  const [type,method] = symbol.split("#");
  return type.length <= 501 && (method === undefined || method.length <= 141);
}

function validateConfig(config) {
  if (!config || !path.isAbsolute(config.java ?? "") || !Array.isArray(config.classpath) || !config.classpath.length ||
      !config.classpath.every(entry => typeof entry === "string" && path.isAbsolute(entry) && !entry.includes(path.delimiter))) {
    throw new Error("Java analysis requires an administrator-provided JVM and absolute classpath");
  }
}

function safeSourceRoot(value) {
  if (typeof value !== "string" || !value.length || value.length > 240 || /[\\\0-\x1f\x7f]/.test(value) ||
      path.isAbsolute(value) || path.win32.isAbsolute(value) || value.endsWith("/")) return false;
  const parts = value.split("/");
  return parts.every(part => part && part !== "." && part !== ".." && !/[. ]$/.test(part));
}

function javaEnvironment() {
  return {PATH:process.env.PATH, SystemRoot:process.env.SystemRoot, LANG:"C.UTF-8"};
}

// classpath 与 JVM 来自节点管理员配置。分析器只收到本次授权文件的内容。
export function queryJava(config, file, symbol, snapshot, signal) {
  if (!file.endsWith(".java") || snapshot.content === null) throw new Error("expected a readable Java source file");
  if (!legacySymbolPattern.test(symbol)) throw new Error("invalid Java symbol");
  validateConfig(config);
  return new Promise((resolve, reject) => {
    const base = path.basename(file);
    const child = execFile(config.java, ["-Xmx384m","-Djava.awt.headless=true","-cp",config.classpath.join(path.delimiter),
      "org.cloide.analysis.Symbols","--file",symbol,base], {cwd:tmpdir(), windowsHide:true, signal, timeout:15000,
      maxBuffer:256*1024, env:javaEnvironment()}, (err,stdout) => {
      if (err) { reject(new Error("Java analysis did not complete")); return; }
      try {
        const hits = JSON.parse(stdout);
        if (!Array.isArray(hits) || hits.some(hit => hit.sourceSha256 !== snapshot.hash || hit.file !== base)) {
          throw new Error("Java result does not describe the current source");
        }
        resolve(hits.map(hit => ({...hit,file})));
      } catch (error) { reject(error); }
    });
    child.stdin.on("error", error => { if (error.code !== "EPIPE") reject(error); });
    child.stdin.end(snapshot.content,"utf8");
  });
}

function execAnalysis(config, args, signal) {
  return new Promise((resolve, reject) => {
    execFile(config.java, ["-Xmx384m","-Djava.awt.headless=true","-cp",config.classpath.join(path.delimiter),
      "org.cloide.analysis.Symbols",...args], {cwd:tmpdir(),windowsHide:true,signal,timeout:15000,
      maxBuffer:512*1024,env:javaEnvironment()}, (error, stdout) => {
      if (error) { reject(new Error("Java workspace analysis did not complete")); return; }
      try { resolve(JSON.parse(stdout)); } catch { reject(new Error("Java workspace analysis returned invalid JSON")); }
    });
  });
}

/**
 * 在已物化的任务工作树中查询 Java。返回前重读每个白名单内文件，
 * 不信任分析进程报告的路径、提交或摘要。
 */
export async function queryJavaWorkspace(config, ws, policy, options, signal) {
  validateConfig(config);
  if (!options || !validWorkspaceSymbol(options.symbol)) throw new Error("invalid Java symbol");
  if (!/^[0-9a-f]{40}$/.test(options.baseSha ?? "")) throw new Error("invalid Java workspace baseSha");
  if (!Array.isArray(policy?.files) || !policy.files.every(file => safeSourceRoot(file))) throw new Error("invalid Java workspace policy");
  const allowed = new Set(policy.files);
  let sourceRoots;
  if (options.sourceRoots !== undefined) {
    if (!Array.isArray(options.sourceRoots) || !options.sourceRoots.length || options.sourceRoots.length > 32 ||
        !options.sourceRoots.every(safeSourceRoot) || new Set(options.sourceRoots).size !== options.sourceRoots.length) {
      throw new Error("invalid Java workspace sourceRoots");
    }
    sourceRoots = [...options.sourceRoots].sort();
  }
  const includeDeps = options.includeDeps ?? true;
  if (typeof includeDeps !== "boolean") throw new Error("invalid Java workspace includeDeps");
  if (!ws || typeof ws.read !== "function" || typeof ws.tree !== "string") throw new Error("invalid Java workspace");
  const args = ["--workspace",ws.tree,options.symbol,"--commit",options.baseSha];
  if (includeDeps) args.push("--deps");
  if (sourceRoots) args.push(...sourceRoots);
  const result = await execAnalysis(config,args,signal);
  if (!result || result.commitSha !== options.baseSha || !Array.isArray(result.sourceRoots) ||
      !result.sourceRoots.every(sourceRoot => sourceRoot === "" || safeSourceRoot(sourceRoot)) ||
      !Array.isArray(result.symbols) || !Array.isArray(result.dependencies)) {
    throw new Error("Java workspace result does not describe the requested commit");
  }
  const symbols = [];
  for (const hit of result.symbols) {
    if (!hit || !allowed.has(hit.file) || !["class","method"].includes(hit.kind) || typeof hit.name !== "string" ||
        !Number.isInteger(hit.line) || hit.line < 1 || !/^[0-9a-f]{64}$/.test(hit.sourceSha256 ?? "")) {
      throw new Error("Java workspace symbol is outside project policy");
    }
    const current = await ws.read(hit.file);
    if (current.content === null || current.hash !== hit.sourceSha256) {
      throw new Error("Java workspace symbol does not describe the current source");
    }
    symbols.push({kind:hit.kind,name:hit.name,file:hit.file,line:hit.line,sourceSha256:hit.sourceSha256});
  }
  const dependencies = [];
  for (const dependency of result.dependencies) {
    if (!dependency || !["extends","implements","field","parameter","return","import"].includes(dependency.relation) ||
        typeof dependency.name !== "string" || typeof dependency.external !== "boolean") {
      throw new Error("invalid Java workspace dependency");
    }
    if (dependency.external === true) {
      dependencies.push({relation:dependency.relation,name:dependency.name,file:null,line:null,sourceSha256:null,external:true});
      continue;
    }
    if (!allowed.has(dependency.file)) {
      dependencies.push({relation:dependency.relation,name:dependency.name,file:null,line:null,
        sourceSha256:null,external:true,outsidePolicy:true});
      continue;
    }
    if (!Number.isInteger(dependency.line) || dependency.line < 1 || !/^[0-9a-f]{64}$/.test(dependency.sourceSha256 ?? "")) {
      throw new Error("invalid Java workspace dependency source");
    }
    const current = await ws.read(dependency.file);
    if (current.content === null || current.hash !== dependency.sourceSha256) {
      throw new Error("Java workspace dependency does not describe the current source");
    }
    dependencies.push({relation:dependency.relation,name:dependency.name,file:dependency.file,line:dependency.line,
      sourceSha256:dependency.sourceSha256,external:false});
  }
  return {commitSha:result.commitSha,sourceRoots:[...result.sourceRoots],symbols,dependencies};
}
