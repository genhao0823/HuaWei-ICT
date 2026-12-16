import { readFileSync, readdirSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

export const REQUIRED_DOCUMENTS = Object.freeze([
  'LICENSE',
  'README.md',
  'CONTRIBUTING.md',
  'SECURITY.md',
  'docs/tech-summary/upstream-components.md',
  'docs/tech-summary/支持矩阵与兼容窗口.md',
  'docs/ops-manual/双机联调与环境核验手册.md',
]);

export const REQUIRED_PACKAGE_SPECS = Object.freeze([
  'LICENSE',
  'SECURITY.md',
  'CONTRIBUTING.md',
  'docs/tech-summary',
  'docs/ops-manual',
]);

const PATH_SCAN_FILES = Object.freeze([
  'server/pom.xml',
  'agent/go.mod',
  'worker/package.json',
  'worker/java-analysis/pom.xml',
  'scripts/release/build-kit.py',
]);
const CATEGORY_ORDER = Object.freeze(['文档', '版本', '路径', '依赖', '组包']);
const REPOSITORY_ROOT = fileURLToPath(new URL('../../', import.meta.url));
const NODE_ENGINE = '>=24.0.0';
const WORKFLOW = '.github/workflows/release-candidate.yml';

function posix(value) {
  return value.replaceAll('\\', '/');
}

function addIssue(context, category, code, file, message, line) {
  const key = `${category}\0${code}\0${file ?? ''}\0${line ?? ''}\0${message}`;
  if (context.issueKeys.has(key)) return;
  context.issueKeys.add(key);
  context.diagnostics.push({
    category,
    code,
    ...(file ? { path: posix(file) } : {}),
    ...(line ? { line } : {}),
    message,
  });
}

function createContext(rootDir) {
  const root = path.resolve(rootDir);
  const readCache = new Map();
  const jsonCache = new Map();
  const xmlCache = new Map();
  let workflowFiles;

  const context = {
    rootDir: root,
    diagnostics: [],
    issueKeys: new Set(),
    summary: {
      documents: REQUIRED_DOCUMENTS.length,
      packageSpecs: REQUIRED_PACKAGE_SPECS.length,
      pathFiles: 0,
      npmDependencies: 0,
      mavenDependencies: 0,
      toolchain: undefined,
    },
    read(file, category, code = 'READ_INPUT') {
      if (!readCache.has(file)) {
        try {
          readCache.set(file, { text: readFileSync(path.join(root, file), 'utf8').replace(/^\uFEFF/, '') });
        } catch (error) {
          readCache.set(file, { error });
        }
      }
      const result = readCache.get(file);
      if (result.error) {
        const reason = result.error?.code === 'ENOENT' ? '文件不存在' : `无法读取（${result.error?.code ?? '未知错误'}）`;
        addIssue(context, category, code, file, `${reason}，无法完成该项治理核验`);
        return null;
      }
      return result.text;
    },
    json(file, category) {
      if (!jsonCache.has(file)) {
        const text = context.read(file, category, 'READ_JSON');
        if (text === null) return null;
        try {
          jsonCache.set(file, { value: JSON.parse(text) });
        } catch (error) {
          jsonCache.set(file, { error });
        }
      }
      const result = jsonCache.get(file);
      if (!result) return null;
      if (result.error) {
        addIssue(context, category, 'INVALID_JSON', file, `JSON 解析失败：${result.error.message}`);
        return null;
      }
      return result.value;
    },
    xml(file, category) {
      if (!xmlCache.has(file)) {
        const text = context.read(file, category, 'READ_XML');
        if (text === null) return null;
        try {
          xmlCache.set(file, { value: parseXml(stripXmlComments(text)) });
        } catch (error) {
          xmlCache.set(file, { error });
        }
      }
      const result = xmlCache.get(file);
      if (!result) return null;
      if (result.error) {
        addIssue(context, category, 'INVALID_XML', file, `XML 结构解析失败：${result.error.message}`);
        return null;
      }
      return result.value;
    },
    workflows(category) {
      if (workflowFiles === undefined) {
        try {
          workflowFiles = readdirSync(path.join(root, '.github/workflows'), { withFileTypes: true })
            .filter((entry) => entry.isFile() && entry.name.endsWith('.yml'))
            .map((entry) => `.github/workflows/${entry.name}`)
            .sort();
        } catch (error) {
          workflowFiles = null;
          addIssue(context, category, 'READ_WORKFLOWS', '.github/workflows', `无法枚举 YAML 工作流（${error?.code ?? '未知错误'}）`);
        }
      }
      return workflowFiles ?? [];
    },
  };
  return context;
}

function maskRange(text) {
  return text.replace(/[^\r\n]/g, ' ');
}

function stripXmlComments(text) {
  return text.replace(/<!--[\s\S]*?(?:-->|$)/g, maskRange);
}

function stripGoComments(text) {
  return text.split(/(?<=\n)/).map((line) => {
    const index = line.indexOf('//');
    return index < 0 ? line : line.slice(0, index) + maskRange(line.slice(index));
  }).join('');
}

/** 保留字符串内容和换行，只把 Python/YAML 的 # 注释替换为空格。 */
function stripHashComments(text, python = false) {
  let output = '';
  let quote = null;
  let escaped = false;
  let index = 0;
  while (index < text.length) {
    if (!python && (text[index] === '\n' || text[index] === '\r')) {
      quote = null;
      escaped = false;
    }
    if (quote) {
      const character = text[index];
      output += character;
      index += 1;
      if (escaped) {
        escaped = false;
        continue;
      }
      if (character === '\\') {
        escaped = true;
        continue;
      }
      if (text.startsWith(quote, index - quote.length)) {
        // 三引号需要消费完整个终止分隔符。
        if (quote.length === 3 && index < text.length + 1 && text.slice(index - 3, index) === quote) quote = null;
        else if (quote.length === 1) quote = null;
      }
      continue;
    }
    if (text.startsWith("'''", index) || text.startsWith('"""', index)) {
      quote = text.slice(index, index + 3);
      output += quote;
      index += 3;
      escaped = false;
      continue;
    }
    if (text[index] === "'" || text[index] === '"') {
      quote = text[index];
      output += quote;
      index += 1;
      escaped = false;
      continue;
    }
    if (text[index] === '#') {
      let end = index;
      while (end < text.length && text[end] !== '\n' && text[end] !== '\r') end += 1;
      output += maskRange(text.slice(index, end));
      index = end;
      continue;
    }
    output += text[index];
    index += 1;
  }
  return output;
}

export function stripSyntaxComments(file, text) {
  if (file.endsWith('.xml')) return stripXmlComments(text);
  if (file.endsWith('.mod')) return stripGoComments(text);
  if (file.endsWith('.py')) return stripHashComments(text, true);
  if (file.endsWith('.yml') || file.endsWith('.yaml')) return stripHashComments(text, false);
  return text;
}

function decodeXml(text) {
  return text.replace(/&(?:#(\d+)|#x([\da-f]+)|amp|lt|gt|quot|apos);/gi, (whole, decimal, hex) => {
    if (decimal) return String.fromCodePoint(Number(decimal));
    if (hex) return String.fromCodePoint(Number.parseInt(hex, 16));
    return ({ amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" })[whole.slice(1, -1).toLowerCase()];
  });
}

/** 面向 Maven POM 的小型结构解析器：保留父子关系，不把依赖插件等混进依赖清单。 */
function parseXml(text) {
  const document = { name: '#document', children: [], text: '' };
  const stack = [document];
  const tagPattern = /<[^>]+>/g;
  let cursor = 0;
  for (const match of text.matchAll(tagPattern)) {
    stack.at(-1).text += text.slice(cursor, match.index);
    cursor = match.index + match[0].length;
    const token = match[0];
    const line = text.slice(0, match.index).split('\n').length;
    if (/^<\?/.test(token) || /^<!/.test(token)) continue;
    const closing = token.match(/^<\/\s*([A-Za-z_][\w.:-]*)\s*>$/);
    if (closing) {
      const expected = stack.at(-1).name;
      if (stack.length === 1 || expected !== closing[1]) {
        throw new Error(`第 ${line} 行闭合标签 ${closing[1]} 与 ${expected} 不匹配`);
      }
      stack.pop();
      continue;
    }
    const opening = token.match(/^<\s*([A-Za-z_][\w.:-]*)(?:\s[\s\S]*?)?\/?\s*>$/);
    if (!opening) throw new Error(`第 ${line} 行存在无法识别的 XML 标签`);
    const element = { name: opening[1], children: [], text: '', line };
    stack.at(-1).children.push(element);
    if (!token.endsWith('/>')) stack.push(element);
  }
  stack.at(-1).text += text.slice(cursor);
  if (stack.length !== 1) throw new Error(`标签 ${stack.at(-1).name} 未闭合`);
  return document;
}

function child(element, name) {
  return element?.children.find((item) => item.name === name);
}

function children(element, name) {
  return element?.children.filter((item) => item.name === name) ?? [];
}

function value(element) {
  return element ? decodeXml(element.text).trim() : undefined;
}

function yamlScalar(raw) {
  const text = raw.trim();
  if (text.startsWith("'") && text.endsWith("'")) return text.slice(1, -1).replaceAll("''", "'");
  if (text.startsWith('"') && text.endsWith('"')) {
    try { return JSON.parse(text); } catch { return text.slice(1, -1); }
  }
  return text;
}

/** 只读取 actions/setup-java 与 setup-node 的 with 映射，不扫描无关的版本字符串。 */
export function parseWorkflowToolchain(text) {
  const clean = stripHashComments(text, false);
  const lines = clean.split(/\r?\n/);
  const actions = [];
  for (let index = 0; index < lines.length; index += 1) {
    const use = lines[index].match(/^(\s*)-\s+uses\s*:\s*(.*?)\s*$/);
    if (!use) continue;
    const actionText = yamlScalar(use[2]);
    const match = actionText.match(/^actions\/setup-(java|node)@/i);
    if (!match) continue;
    const action = match[1].toLowerCase();
    const indent = use[1].length;
    const inputs = {};
    let withIndent = null;
    for (let next = index + 1; next < lines.length; next += 1) {
      const line = lines[next];
      if (!line.trim()) continue;
      const currentIndent = line.match(/^\s*/)[0].length;
      if (currentIndent <= indent) break;
      if (withIndent !== null && currentIndent <= withIndent) break;
      const withMatch = line.match(/^(\s*)with\s*:\s*$/);
      if (withMatch) {
        withIndent = withMatch[1].length;
        continue;
      }
      if (withIndent === null) continue;
      const input = line.match(/^\s*(distribution|java-version|node-version)\s*:\s*(.*?)\s*$/);
      if (input) inputs[input[1]] = yamlScalar(input[2]);
    }
    actions.push({ action, line: index + 1, inputs });
  }
  return actions;
}

function parseServerPom(context) {
  const document = context.xml('server/pom.xml', '版本');
  const project = child(document, 'project');
  if (!project) {
    if (document) addIssue(context, '版本', 'MISSING_PROJECT', 'server/pom.xml', '缺少 project 根元素，无法读取 Java 与 Spring Boot 版本');
    return {};
  }
  const properties = child(project, 'properties');
  const javaElement = child(properties, 'java.version') ?? child(properties, 'maven.compiler.release');
  const java = value(javaElement);
  const alternateJava = child(properties, 'java.version') && child(properties, 'maven.compiler.release')
    ? value(child(properties, 'maven.compiler.release')) : undefined;
  if (alternateJava && alternateJava !== java) {
    addIssue(context, '版本', 'CONFLICTING_JAVA', 'server/pom.xml', `java.version（${java}）与 maven.compiler.release（${alternateJava}）互相矛盾`);
  }
  if (!java) addIssue(context, '版本', 'MISSING_JAVA', 'server/pom.xml', 'properties 中缺少非空 java.version 或 maven.compiler.release');
  const parent = child(project, 'parent');
  let springBoot;
  if (parent && value(child(parent, 'groupId')) === 'org.springframework.boot'
      && value(child(parent, 'artifactId')) === 'spring-boot-starter-parent') {
    springBoot = value(child(parent, 'version'));
    if (!springBoot) addIssue(context, '版本', 'MISSING_SPRING_BOOT', 'server/pom.xml', 'spring-boot-starter-parent 的 version 为空');
  } else {
    addIssue(context, '版本', 'MISSING_SPRING_PARENT', 'server/pom.xml', 'parent 必须明确指向 org.springframework.boot:spring-boot-starter-parent');
  }
  return { java, springBoot };
}

function parseGoDirective(context) {
  const text = context.read('agent/go.mod', '版本');
  if (text === null) return undefined;
  const match = stripGoComments(text).match(/^[ \t]*go[ \t]+([0-9]+(?:\.[0-9]+){1,2})[ \t]*$/m);
  if (!match) addIssue(context, '版本', 'MISSING_GO', 'agent/go.mod', '缺少独立的 go 指令及明确主.次版本');
  return match?.[1];
}

function normalizedEngine(engine) {
  return typeof engine === 'string' ? engine.replace(/\s+/g, '') : '';
}

function versionPattern(version) {
  const escaped = version.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  return new RegExp(`(?<![A-Za-z0-9._-])${escaped}(?![A-Za-z0-9._-])`);
}

function containsVersion(line, version) {
  return Boolean(version) && versionPattern(version).test(line);
}

function isCiEntry(line) {
  return /(?:\bCI\b|workflow|release-candidate|GitHub\s+Actions)/i.test(line);
}

function matrixEntries(text, technology) {
  return text.split(/\r?\n/)
    .map((line, index) => ({ line, lineNumber: index + 1 }))
    .filter(({ line }) => technology.test(line) && !/^\s*\|?\s*:?-{3,}/.test(line));
}

function inspectToolchains(context) {
  const server = parseServerPom(context);
  const go = parseGoDirective(context);
  const worker = context.json('worker/package.json', '版本');
  const nodeEngine = worker && typeof worker === 'object' && !Array.isArray(worker)
    && worker.engines && typeof worker.engines === 'object' && !Array.isArray(worker.engines)
    ? worker.engines.node : undefined;
  if (normalizedEngine(nodeEngine) !== NODE_ENGINE) {
    addIssue(context, '版本', 'NODE_ENGINE', 'worker/package.json', `engines.node 必须明确为 ${NODE_ENGINE}，实际为 ${String(nodeEngine ?? '未声明')}`);
  }

  const workflowText = context.read(WORKFLOW, '版本');
  const actions = workflowText === null ? [] : parseWorkflowToolchain(workflowText);
  const javaActions = actions.filter((item) => item.action === 'java');
  const nodeActions = actions.filter((item) => item.action === 'node');
  if (workflowText !== null && javaActions.length === 0) {
    addIssue(context, '版本', 'MISSING_SETUP_JAVA', WORKFLOW, '未找到 actions/setup-java 步骤，无法确认 Temurin 与 java-version');
  }
  if (workflowText !== null && nodeActions.length === 0) {
    addIssue(context, '版本', 'MISSING_SETUP_NODE', WORKFLOW, '未找到 actions/setup-node 步骤，无法确认 node-version: 24');
  }
  for (const item of javaActions) {
    if (!item.inputs.distribution) addIssue(context, '版本', 'MISSING_DISTRIBUTION', WORKFLOW, `第 ${item.line} 行 setup-java 的 with 缺少 distribution`, item.line);
    if ((item.inputs.distribution ?? '').toLowerCase() !== 'temurin') {
      addIssue(context, '版本', 'JAVA_DISTRIBUTION', WORKFLOW, `distribution 必须为 temurin，实际为 ${item.inputs.distribution ?? '未声明'}`, item.line);
    }
    if (!item.inputs['java-version']) addIssue(context, '版本', 'MISSING_WORKFLOW_JAVA', WORKFLOW, `第 ${item.line} 行 setup-java 的 with 缺少 java-version`, item.line);
    if (server.java && item.inputs['java-version'] && item.inputs['java-version'] !== server.java) {
      addIssue(context, '版本', 'WORKFLOW_JAVA_DRIFT', WORKFLOW, `CI java-version ${item.inputs['java-version']} 与 server/pom.xml Java release ${server.java} 不一致`, item.line);
    }
  }
  for (const item of nodeActions) {
    if (!item.inputs['node-version']) addIssue(context, '版本', 'MISSING_WORKFLOW_NODE', WORKFLOW, `第 ${item.line} 行 setup-node 的 with 缺少 node-version`, item.line);
    if (item.inputs['node-version'] && item.inputs['node-version'] !== '24') {
      addIssue(context, '版本', 'WORKFLOW_NODE', WORKFLOW, `CI node-version 必须为 24，实际为 ${item.inputs['node-version']}`, item.line);
    }
  }

  const matrixText = context.read('docs/tech-summary/支持矩阵与兼容窗口.md', '版本', 'READ_MATRIX');
  if (matrixText !== null) {
    const javaAll = matrixEntries(matrixText, /(?:\bJava\b|\bJDK\b)/i);
    const springAll = matrixEntries(matrixText, /\bSpring\s*Boot\b/i);
    const goAll = matrixEntries(matrixText, /(?:\bGo\b|\bGolang\b)/i);
    const nodeAll = matrixEntries(matrixText, /\bNode(?:\.js|js)?\b/i);
    // 优先选取引用真实版本输入的工具链行；这能避免后半篇兼容性说明抢走对应条目。
    // 没有仓库证据锚点时，CI 行不能代替基础工具链条目；单条合并写法仍可回退复用。
    const primary = (entries, evidence) => {
      const anchored = entries.filter(({ line }) => evidence.test(line));
      if (anchored.length) return anchored;
      const nonCi = entries.filter(({ line }) => !isCiEntry(line));
      return nonCi.length ? nonCi : entries;
    };
    const java = primary(javaAll, /server\/pom\.xml|java\.version|maven\.compiler\.release/i);
    const spring = primary(springAll, /server\/pom\.xml|spring-boot-starter-parent/i);
    const goEntries = primary(goAll, /agent\/go\.mod|\bgo\s+directive\b|\bgo\s+[0-9]/i);
    const node = primary(nodeAll, /worker\/package\.json|engines\.node|Worker\s*安装基线/i);
    const requireEntry = (entries, version, label, code) => {
      if (version && !entries.some(({ line }) => containsVersion(line, version))) {
        addIssue(context, '版本', code, 'docs/tech-summary/支持矩阵与兼容窗口.md', `${label}对应条目未明确声明实际版本 ${version}，其他组件或上下文中的裸版本不计入`);
      }
    };
    requireEntry(java, server.java, 'Java', 'MATRIX_JAVA');
    requireEntry(spring, server.springBoot, 'Spring Boot', 'MATRIX_SPRING_BOOT');
    requireEntry(goEntries, go, 'Go', 'MATRIX_GO');
    if (normalizedEngine(nodeEngine) && !node.some(({ line }) => normalizedEngine(line).includes(normalizedEngine(nodeEngine)))) {
      addIssue(context, '版本', 'MATRIX_NODE_ENGINE', 'docs/tech-summary/支持矩阵与兼容窗口.md', `Node.js 对应条目未明确声明 Worker engines.node：${nodeEngine}`);
    }
    const ciJava = javaAll.filter(({ line }) => isCiEntry(line));
    const ciNode = nodeAll.filter(({ line }) => isCiEntry(line));
    for (const item of javaActions) {
      const version = item.inputs['java-version'];
      if (version && !ciJava.some(({ line }) => containsVersion(line, version))) {
        addIssue(context, '版本', 'MATRIX_CI_JAVA', 'docs/tech-summary/支持矩阵与兼容窗口.md', `CI Java 条目未明确声明 workflow java-version ${version}`);
      }
    }
    if (javaActions.some((item) => item.inputs.distribution)
        && !javaAll.some(({ line }) => /temurin/i.test(line))) {
      addIssue(context, '版本', 'MATRIX_JAVA_DISTRIBUTION', 'docs/tech-summary/支持矩阵与兼容窗口.md', 'Java/CI 对应条目未明确声明 Eclipse Temurin 发行版');
    }
    for (const item of nodeActions) {
      const version = item.inputs['node-version'];
      if (version && !ciNode.some(({ line }) => containsVersion(line, version))) {
        addIssue(context, '版本', 'MATRIX_CI_NODE', 'docs/tech-summary/支持矩阵与兼容窗口.md', `CI Node.js 条目未明确声明 workflow node-version ${version}；engines 的 ${NODE_ENGINE} 不能代替该项`);
      }
    }
  }
  context.summary.toolchain = {
    java: server.java,
    springBoot: server.springBoot,
    go,
    nodeEngine,
    workflowJava: [...new Set(javaActions.map((item) => item.inputs['java-version']).filter(Boolean))],
    workflowNode: [...new Set(nodeActions.map((item) => item.inputs['node-version']).filter(Boolean))],
  };
}

function addPathIssue(context, file, line, kind, matched) {
  const description = kind === 'absolute' ? '开发者本机绝对路径' : 'harness/ 或 ide/ 本地上游输入路径';
  addIssue(context, '路径', kind === 'absolute' ? 'LOCAL_ABSOLUTE_PATH' : 'LOCAL_UPSTREAM_PATH', file,
    `发现${description}“${matched}”；发行输入必须使用仓库相对、可追溯路径`, line);
}

function hasPathContext(line) {
  return /source_files\s*\(|\bPath\s*\(|(?:^|[\s"'{(])(?:[\w-]*(?:path|file|dir(?:ectory)?)|cwd|input|working-directory)[\w-]*\s*[:=]|(?:^|\s)(?:cd|node|python3?|go|npm|npx|bash|sh)\s+/i.test(line);
}

export function findForbiddenInputPaths(file, source) {
  const text = stripSyntaxComments(file, source);
  const findings = [];
  const keys = new Set();
  const lines = text.split(/\r?\n/);
  for (let index = 0; index < lines.length; index += 1) {
    const line = lines[index];
    const patterns = [
      { kind: 'absolute', regex: /(?<![A-Za-z0-9])[A-Za-z]:[\\/][^\r\n"'<>|?*]*/g },
      { kind: 'absolute', regex: /(?<![A-Za-z0-9_.:~-])\/(?:Users|home)(?:\/[^\s"'`<>\\}\]),;]*)?/g },
      { kind: 'local', regex: /(?<![A-Za-z0-9_@.-])(?:\.{1,2}[\\/])?(?:harness|ide)(?:[\\/][^\s"'`<>|),;\]}]*)?/gi },
    ];
    for (const { kind, regex } of patterns) {
      for (const match of line.matchAll(regex)) {
        const matched = match[0];
        if (kind === 'local') {
          const hasParentPath = /^\.\.?[\\/]/.test(matched);
          const hasChildPath = /^(?:harness|ide)[\\/].+/i.test(matched);
          if (!hasParentPath && !hasChildPath && !hasPathContext(line)) continue;
        }
        const key = `${kind}\0${matched}`;
        if (keys.has(key)) continue;
        keys.add(key);
        findings.push({ kind, path: matched, line: index + 1 });
      }
    }
  }
  return findings;
}

function inspectPaths(context) {
  const files = [...PATH_SCAN_FILES, ...context.workflows('路径')];
  context.summary.pathFiles = files.length;
  for (const file of files) {
    const text = context.read(file, '路径');
    if (text === null) continue;
    for (const finding of findForbiddenInputPaths(file, text)) {
      addPathIssue(context, file, finding.line, finding.kind, finding.path);
    }
  }
}

function resolveMavenVersion(rawVersion, project) {
  if (!rawVersion) return rawVersion;
  const match = rawVersion.match(/^\$\{([^}]+)\}$/);
  if (!match) return rawVersion;
  if (match[1] === 'project.version' || match[1] === 'pom.version') return value(child(project, 'version'));
  return value(child(child(project, 'properties'), match[1]));
}

function containsCoordinate(text, coordinate) {
  const escaped = coordinate.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  return new RegExp(`(?<![A-Za-z0-9_./-])${escaped}(?![A-Za-z0-9._-])`).test(text);
}

function inspectDependencies(context) {
  const upstream = context.read('docs/tech-summary/upstream-components.md', '依赖', 'READ_UPSTREAM');
  const worker = context.json('worker/package.json', '依赖');
  if (worker && typeof worker === 'object' && !Array.isArray(worker)) {
    const dependencies = worker.dependencies;
    if (!dependencies || typeof dependencies !== 'object' || Array.isArray(dependencies)) {
      addIssue(context, '依赖', 'NPM_DEPENDENCIES', 'worker/package.json', 'dependencies 必须是 name/version 对象');
    } else {
      for (const [name, version] of Object.entries(dependencies)) {
        context.summary.npmDependencies += 1;
        if (!name || typeof version !== 'string' || !version.trim()) {
          addIssue(context, '依赖', 'INVALID_NPM_DEPENDENCY', 'worker/package.json', `npm 依赖 ${name || '（空名称）'} 缺少明确的非空版本`);
          continue;
        }
        const coordinate = `${name}@${version}`;
        if (upstream !== null && !containsCoordinate(upstream, coordinate)) {
          addIssue(context, '依赖', 'UNREGISTERED_NPM', 'worker/package.json', `npm 依赖 ${coordinate} 未在 docs/tech-summary/upstream-components.md 登记完整 name@version 坐标`);
        }
      }
    }
  }

  const document = context.xml('worker/java-analysis/pom.xml', '依赖');
  const project = child(document, 'project');
  if (!project) {
    if (document) addIssue(context, '依赖', 'MISSING_ANALYSIS_PROJECT', 'worker/java-analysis/pom.xml', '缺少 project 根元素，无法枚举 Maven 依赖');
    return;
  }
  const dependencyContainer = child(project, 'dependencies');
  for (const dependency of children(dependencyContainer, 'dependency')) {
    const scope = (value(child(dependency, 'scope')) ?? 'compile').toLowerCase();
    if (scope === 'test') continue;
    context.summary.mavenDependencies += 1;
    const groupId = value(child(dependency, 'groupId'));
    const artifactId = value(child(dependency, 'artifactId'));
    const rawVersion = value(child(dependency, 'version'));
    const version = resolveMavenVersion(rawVersion, project);
    if (!groupId || !artifactId || !version) {
      addIssue(context, '依赖', 'INVALID_MAVEN_DEPENDENCY', 'worker/java-analysis/pom.xml', `非测试 Maven 依赖缺少可解析的 groupId/artifactId/version（${groupId ?? '?'}:${artifactId ?? '?'}:${rawVersion ?? '?'}）`, dependency.line);
      continue;
    }
    if (upstream === null) continue;
    const fullCoordinate = `${groupId}:${artifactId}:${version}`;
    if (containsCoordinate(upstream, fullCoordinate)) continue;
    const shortCoordinate = `${groupId}:${artifactId}`;
    const acceptedElsewhere = upstream.split(/\r?\n/).some((line) => containsCoordinate(line, shortCoordinate) && containsVersion(line, version));
    if (!acceptedElsewhere) {
      addIssue(context, '依赖', 'UNREGISTERED_MAVEN', 'worker/java-analysis/pom.xml', `Maven 非测试依赖 ${fullCoordinate} 未在 docs/tech-summary/upstream-components.md 登记；需完整坐标，或同一 Markdown 行包含 ${shortCoordinate} 与明确版本 ${version}`, dependency.line);
    }
  }
}

/** 返回成对括号内部的位置；跳过 Python 字符串，避免括号破坏 source_files 区域。 */
function matchingParenthesis(text, opening) {
  let depth = 0;
  let quote = null;
  let escaped = false;
  for (let index = opening; index < text.length; index += 1) {
    const character = text[index];
    if (quote) {
      if (escaped) escaped = false;
      else if (character === '\\') escaped = true;
      else if (text.startsWith(quote, index)) {
        index += quote.length - 1;
        quote = null;
      }
      continue;
    }
    if (text.startsWith("'''", index) || text.startsWith('"""', index)) {
      quote = text.slice(index, index + 3);
      index += 2;
    } else if (character === "'" || character === '"') quote = character;
    else if (character === '(') depth += 1;
    else if (character === ')') {
      depth -= 1;
      if (depth === 0) return index;
    }
  }
  return -1;
}

function pythonStrings(text) {
  const values = [];
  for (let index = 0; index < text.length; index += 1) {
    let quote;
    if (text.startsWith("'''", index) || text.startsWith('"""', index)) quote = text.slice(index, index + 3);
    else if (text[index] === "'" || text[index] === '"') quote = text[index];
    else continue;
    const start = index + quote.length;
    let cursor = start;
    let escaped = false;
    let contents = '';
    while (cursor < text.length) {
      if (escaped) {
        contents += `\\${text[cursor]}`;
        escaped = false;
        cursor += 1;
      } else if (text[cursor] === '\\') {
        escaped = true;
        cursor += 1;
      } else if (text.startsWith(quote, cursor)) {
        values.push(contents);
        break;
      } else {
        contents += text[cursor];
        cursor += 1;
      }
    }
    index = cursor + quote.length - 1;
  }
  return values;
}

function lineStartOffsets(text) {
  const offsets = [0];
  for (let index = 0; index < text.length; index += 1) if (text[index] === '\n') offsets.push(index + 1);
  return offsets;
}

function lineAt(offsets, index) {
  let low = 0;
  let high = offsets.length;
  while (low + 1 < high) {
    const middle = Math.floor((low + high) / 2);
    if (offsets[middle] <= index) low = middle;
    else high = middle;
  }
  return low;
}

/** 找 for <变量> in source_files(...): 的真实循环体，函数定义和循环外字符串不算清单。 */
function sourceFileLoops(text) {
  const offsets = lineStartOffsets(text);
  const lines = text.split(/\r?\n/);
  const loops = [];
  const pattern = /\bfor\s+([A-Za-z_]\w*)\s+in\s+source_files\s*\(/g;
  for (const match of text.matchAll(pattern)) {
    const opening = match.index + match[0].lastIndexOf('(');
    const closing = matchingParenthesis(text, opening);
    if (closing < 0) continue;
    const headerLine = lineAt(offsets, match.index);
    const endLine = lineAt(offsets, closing);
    const indent = lines[headerLine].match(/^\s*/)[0].length;
    const body = [];
    for (let index = endLine + 1; index < lines.length; index += 1) {
      if (lines[index].trim() && lines[index].match(/^\s*/)[0].length <= indent) break;
      body.push({ text: lines[index], number: index + 1 });
    }
    loops.push({
      variable: match[1],
      call: text.slice(opening + 1, closing),
      body,
      line: headerLine + 1,
    });
  }
  return loops;
}

function ifBlocks(loop) {
  const blocks = [];
  for (let index = 0; index < loop.body.length; index += 1) {
    const line = loop.body[index];
    const header = line.text.match(/^\s*if\s+(.+?):\s*$/);
    if (!header) continue;
    const indent = line.text.match(/^\s*/)[0].length;
    const body = [];
    for (let next = index + 1; next < loop.body.length; next += 1) {
      const candidate = loop.body[next];
      if (candidate.text.trim() && candidate.text.match(/^\s*/)[0].length <= indent) break;
      body.push(candidate.text);
    }
    blocks.push({ header: header[1], body: body.join('\n'), line: line.number });
  }
  return blocks;
}

function hasStringLiteral(text, expected) {
  return pythonStrings(text).includes(expected);
}

function inspectPackaging(context) {
  const file = 'scripts/release/build-kit.py';
  const text = context.read(file, '组包');
  if (text === null) return;
  const clean = stripHashComments(text, true);
  const loops = sourceFileLoops(clean);
  if (loops.length === 0) {
    addIssue(context, '组包', 'NO_SOURCE_FILE_LOOP', file, '未找到 for <变量> in source_files(...): 打包遍历，无法确认清单和敏感材料守卫的结构');
  }
  const specs = new Set(loops.flatMap((loop) => pythonStrings(loop.call)));
  for (const required of REQUIRED_PACKAGE_SPECS) {
    if (!specs.has(required)) {
      addIssue(context, '组包', 'MISSING_PACKAGE_SPEC', file, `source_files(...) 打包清单缺少“${required}”；函数定义、注释或其他区域的同名字符串不计入`);
    }
  }
  const guards = loops.flatMap((loop) => ifBlocks(loop).map((block) => ({ ...block, variable: loop.variable })));
  const requirements = [
    { suffix: '.env', property: 'name', code: 'ENV_GUARD' },
    { suffix: '.pem', property: 'suffix', code: 'PEM_GUARD' },
    { suffix: '.key', property: 'suffix', code: 'KEY_GUARD' },
  ];
  for (const requirement of requirements) {
    const guarded = guards.some((block) => new RegExp(`\\b${block.variable}\\.${requirement.property}\\b`).test(block.header)
      && hasStringLiteral(block.header, requirement.suffix) && /\braise\b/.test(block.body));
    if (!guarded) {
      addIssue(context, '组包', requirement.code, file, `source_files 遍历区域缺少同时检查打包文件并 raise 的 ${requirement.suffix} 敏感材料守卫（需判断文件 ${requirement.property}）`);
    }
  }
}

const CHECKS = [
  ['文档', inspectDocuments],
  ['版本', inspectToolchains],
  ['路径', inspectPaths],
  ['依赖', inspectDependencies],
  ['组包', inspectPackaging],
];

function inspectDocuments(context) {
  for (const file of REQUIRED_DOCUMENTS) {
    const text = context.read(file, '文档', 'MISSING_DOCUMENT');
    if (text !== null && !text.trim()) addIssue(context, '文档', 'EMPTY_DOCUMENT', file, '必需文档为空或仅包含空白字符');
  }
}

function runCheck(rootDir, category, check) {
  const context = createContext(rootDir);
  try {
    check(context);
  } catch (error) {
    addIssue(context, category, 'VERIFIER_ERROR', undefined, `核验器无法完成检查：${error.message}`);
  }
  return context.diagnostics;
}

export function checkRequiredDocuments(rootDir = REPOSITORY_ROOT) {
  return runCheck(rootDir, '文档', inspectDocuments);
}

export function checkToolchainVersions(rootDir = REPOSITORY_ROOT) {
  return runCheck(rootDir, '版本', inspectToolchains);
}

export function checkInputPaths(rootDir = REPOSITORY_ROOT) {
  return runCheck(rootDir, '路径', inspectPaths);
}

export function checkDependencyRegistration(rootDir = REPOSITORY_ROOT) {
  return runCheck(rootDir, '依赖', inspectDependencies);
}

export function checkReleasePackaging(rootDir = REPOSITORY_ROOT) {
  return runCheck(rootDir, '组包', inspectPackaging);
}

export function verifyGovernanceInputs(rootDir = REPOSITORY_ROOT) {
  const context = createContext(rootDir);
  for (const [category, check] of CHECKS) {
    try {
      check(context);
    } catch (error) {
      addIssue(context, category, 'VERIFIER_ERROR', undefined, `核验器无法完成检查：${error.message}`);
    }
  }
  context.diagnostics.sort((left, right) => {
    const category = CATEGORY_ORDER.indexOf(left.category) - CATEGORY_ORDER.indexOf(right.category);
    return category || left.path?.localeCompare(right.path) || 0;
  });
  return {
    ok: context.diagnostics.length === 0,
    rootDir: context.rootDir,
    diagnostics: context.diagnostics,
    summary: { ...context.summary },
  };
}

export function formatDiagnostics(diagnostics) {
  const grouped = new Map(CATEGORY_ORDER.map((category) => [category, []]));
  for (const diagnostic of diagnostics) grouped.get(diagnostic.category)?.push(diagnostic);
  const lines = [];
  for (const category of CATEGORY_ORDER) {
    const items = grouped.get(category);
    if (!items?.length) continue;
    lines.push(`【${category}】`);
    for (const item of items) {
      const location = item.path ? `${item.path}${item.line ? `:${item.line}` : ''}：` : '';
      lines.push(`- ${location}${item.message}`);
    }
  }
  return lines.join('\n');
}

export function formatSummary(result) {
  const tool = result.summary.toolchain;
  const versions = tool
    ? `Java ${tool.java ?? '?'} / Spring Boot ${tool.springBoot ?? '?'} / Go ${tool.go ?? '?'} / Node ${tool.nodeEngine ?? '?'}，CI Java ${tool.workflowJava.join(',') || '?'}、Node ${tool.workflowNode.join(',') || '?'}`
    : '工具链版本尚未读取';
  return `核验范围：${result.summary.documents} 份必需文档；${versions}；${result.summary.pathFiles} 个路径扫描文件；${result.summary.npmDependencies} 个 npm 与 ${result.summary.mavenDependencies} 个 Maven 非测试依赖；${result.summary.packageSpecs} 项组包清单及 .env/.pem/.key 守卫。`;
}

export function isDirectExecution(metaUrl, scriptPath = process.argv[1]) {
  if (!scriptPath) return false;
  try {
    // 先转成平台路径再统一转成 file URL，兼容 Windows 盘符、反斜杠、空格和 POSIX 路径。
    return pathToFileURL(path.resolve(scriptPath)).href === pathToFileURL(fileURLToPath(metaUrl)).href;
  } catch {
    return false;
  }
}

if (isDirectExecution(import.meta.url)) {
  try {
    const root = process.argv[2] ? path.resolve(process.argv[2]) : REPOSITORY_ROOT;
    const result = verifyGovernanceInputs(root);
    console.log(formatSummary(result));
    if (!result.ok) {
      console.error(`治理输入核验失败，共 ${result.diagnostics.length} 项问题：`);
      console.error(formatDiagnostics(result.diagnostics));
      process.exitCode = 1;
    } else {
      console.log('治理输入核验通过：文档、版本、路径、依赖与组包结构均符合要求。');
    }
  } catch (error) {
    console.error(`治理输入核验器异常终止：${error.message}`);
    process.exitCode = 1;
  }
}
