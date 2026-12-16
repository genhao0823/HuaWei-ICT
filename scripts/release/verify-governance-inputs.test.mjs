import test from 'node:test';
import assert from 'node:assert/strict';
import {
  mkdtempSync,
  mkdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  REQUIRED_DOCUMENTS,
  checkDependencyRegistration,
  checkInputPaths,
  checkReleasePackaging,
  checkRequiredDocuments,
  checkToolchainVersions,
  findForbiddenInputPaths,
  formatDiagnostics,
  formatSummary,
  isDirectExecution,
  parseWorkflowToolchain,
  verifyGovernanceInputs,
} from './verify-governance-inputs.mjs';

const SERVER_POM = `<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>3.4.13</version>
  </parent>
  <groupId>example</groupId><artifactId>server</artifactId><version>1.0.0</version>
  <properties><java.version>21</java.version></properties>
</project>
`;

const ANALYSIS_POM = `<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>example</groupId><artifactId>java-analysis</artifactId><version>1.0.0</version>
  <properties><maven.compiler.release>21</maven.compiler.release><kotlin.version>2.0.21</kotlin.version></properties>
  <dependencies>
    <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-compiler</artifactId><version>2.0.21</version></dependency>
    <dependency><groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId><version>2.18.5</version></dependency>
    <dependency><groupId>example</groupId><artifactId>unregistered-test-only</artifactId><version>9.9.9</version><scope>test</scope></dependency>
  </dependencies>
  <build><plugins><plugin><groupId>example</groupId><artifactId>example-plugin</artifactId><dependencies>
    <dependency><groupId>example</groupId><artifactId>plugin-only-not-project-dependency</artifactId><version>8.8.8</version></dependency>
  </dependencies></plugin></plugins></build>
</project>
`;

const WORKFLOW = `name: candidate
on:
  workflow_dispatch:
jobs:
  kit:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@0123456789abcdef
        with:
          persist-credentials: false
      - uses: actions/setup-java@0123456789abcdef
        with:
          distribution: temurin
          java-version: '21'
      - uses: actions/setup-node@0123456789abcdef
        with:
          node-version: '24'
      - run: test -f .github/workflows/release-candidate.yml
      - run: python3 scripts/release/build-kit.py --output .artifacts/kit
`;

const BUILD_KIT = `#!/usr/bin/env python3
from pathlib import Path

def source_files(*specs):
    return [Path(spec) for spec in specs]

def copy_file(source, target):
    pass

def main():
    stage = Path("stage")
    for rel in source_files(
            "LICENSE", "SECURITY.md", "CONTRIBUTING.md", "README.md",
            "docs/tech-summary", "docs/ops-manual", "worker/package.json"):
        if rel.name in (".env",) or rel.suffix in {".pem", ".key"}:
            raise ValueError("发行输入出现本地运行材料：" + str(rel))
        copy_file(rel, stage / rel)

if __name__ == "__main__":
    main()
`;

const MATRIX = `# 支持矩阵与兼容窗口
| 条目 | 当前固定值 | 说明 |
|---|---|---|
| Java | 21（LTS） | server/pom.xml 的 java.version |
| Spring Boot | 3.4.13 | spring-boot-starter-parent |
| Go | 1.23 | agent/go.mod 的 go directive |
| Node.js（Worker engines.node） | >=24.0.0 | Worker 安装基线 |
| CI（release-candidate.yml workflow） | Eclipse Temurin，Java 21；Node.js 24 | setup-java / setup-node |
| 业务示例的版本字段 21.99 | 21.99 | 不得冒充 Java 工具链 |
`;

const UPSTREAM = `# 上游组件
| 组件 | 坐标 |
|---|---|
| Pi | @earendil-works/pi-coding-agent@1.4.0 |
| Kotlin | org.jetbrains.kotlin:kotlin-compiler:2.0.21 |
| Jackson | com.fasterxml.jackson.core:jackson-databind:2.18.5 |
`;

const FIXTURES = {
  LICENSE: 'MIT License\n',
  'README.md': '# Fixture\n',
  'CONTRIBUTING.md': '# Contributing\n',
  'SECURITY.md': '# Security\n',
  'docs/tech-summary/upstream-components.md': UPSTREAM,
  'docs/tech-summary/支持矩阵与兼容窗口.md': MATRIX,
  'docs/ops-manual/双机联调与环境核验手册.md': '# 双机联调 fixture\n',
  'server/pom.xml': SERVER_POM,
  'agent/go.mod': 'module example/agent\n\ngo 1.23\n',
  'worker/package.json': `${JSON.stringify({
    name: 'fixture-worker',
    private: true,
    engines: { node: '>=24.0.0' },
    scripts: { test: 'node --test' },
    dependencies: { '@earendil-works/pi-coding-agent': '1.4.0' },
  }, null, 2)}\n`,
  'worker/java-analysis/pom.xml': ANALYSIS_POM,
  'scripts/release/build-kit.py': BUILD_KIT,
  '.github/workflows/release-candidate.yml': WORKFLOW,
};

function write(root, relative, contents) {
  const destination = path.join(root, relative);
  mkdirSync(path.dirname(destination), { recursive: true });
  writeFileSync(destination, contents, 'utf8');
}

function fixture(t) {
  const root = mkdtempSync(path.join(tmpdir(), 'governance-inputs-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  for (const [relative, contents] of Object.entries(FIXTURES)) write(root, relative, contents);
  return root;
}

function replace(root, relative, before, after) {
  const original = readFileSync(path.join(root, relative), 'utf8');
  assert.ok(original.includes(before), `${relative} 应包含待替换文本 ${before}`);
  write(root, relative, original.replace(before, after));
}

function changePackage(root, change) {
  const value = JSON.parse(readFileSync(path.join(root, 'worker/package.json'), 'utf8'));
  change(value);
  write(root, 'worker/package.json', `${JSON.stringify(value, null, 2)}\n`);
}

function expectIssue(result, { code, path: expectedPath, category, includes }) {
  const match = result.diagnostics.find((diagnostic) => diagnostic.code === code);
  assert.ok(match, `应产生 ${code} 诊断，实际为 ${JSON.stringify(result.diagnostics, null, 2)}`);
  if (expectedPath) assert.equal(match.path, expectedPath);
  if (category) assert.equal(match.category, category);
  if (includes) {
    for (const text of Array.isArray(includes) ? includes : [includes]) {
      assert.ok(match.message.includes(text), `${code} 的中文诊断应包含“${text}”，实际为 ${match.message}`);
    }
  }
  return match;
}

function expectNoIssue(result, code) {
  assert.ok(!result.diagnostics.some((diagnostic) => diagnostic.code === code), `不应出现 ${code}: ${JSON.stringify(result.diagnostics)}`);
}

test('最小完整正例通过，复用检查均返回空诊断且概要覆盖核验范围', (t) => {
  const root = fixture(t);
  const result = verifyGovernanceInputs(root);
  assert.equal(result.ok, true, JSON.stringify(result.diagnostics, null, 2));
  assert.deepEqual(result.diagnostics, []);
  assert.equal(result.rootDir, path.resolve(root));
  assert.equal(result.summary.documents, 7);
  assert.equal(result.summary.pathFiles, 6);
  assert.equal(result.summary.npmDependencies, 1);
  assert.equal(result.summary.mavenDependencies, 2);
  assert.equal(result.summary.toolchain.java, '21');
  assert.equal(result.summary.toolchain.springBoot, '3.4.13');
  assert.equal(result.summary.toolchain.go, '1.23');
  assert.deepEqual(result.summary.toolchain.workflowNode, ['24']);
  assert.match(formatSummary(result), /必需文档.*Java 21.*npm.*组包清单/);
  assert.deepEqual(checkRequiredDocuments(root), []);
  assert.deepEqual(checkToolchainVersions(root), []);
  assert.deepEqual(checkInputPaths(root), []);
  assert.deepEqual(checkDependencyRegistration(root), []);
  assert.deepEqual(checkReleasePackaging(root), []);
});

test('缺失必需文档产生带路径的中文文档诊断', (t) => {
  const root = fixture(t);
  rmSync(path.join(root, 'README.md'));
  const result = verifyGovernanceInputs(root);
  assert.equal(result.ok, false);
  expectIssue(result, { code: 'MISSING_DOCUMENT', path: 'README.md', category: '文档', includes: ['不存在'] });
});

test('仅空白的必需文档不会被当成有效文档', (t) => {
  const root = fixture(t);
  write(root, 'SECURITY.md', ' \r\n\t\n');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'EMPTY_DOCUMENT', path: 'SECURITY.md', category: '文档', includes: ['为空', '空白'] });
});

const VERSION_DRIFTS = [
  {
    name: 'server Java release 与支持矩阵漂移',
    mutate(root) { replace(root, 'server/pom.xml', '<java.version>21</java.version>', '<java.version>22</java.version>'); },
    code: 'MATRIX_JAVA',
    path: 'docs/tech-summary/支持矩阵与兼容窗口.md',
    includes: ['Java', '22', '对应条目'],
  },
  {
    name: 'Spring Boot parent 与支持矩阵漂移',
    mutate(root) { replace(root, 'server/pom.xml', '<version>3.4.13</version>', '<version>3.4.14</version>'); },
    code: 'MATRIX_SPRING_BOOT',
    path: 'docs/tech-summary/支持矩阵与兼容窗口.md',
    includes: ['Spring Boot', '3.4.14'],
  },
  {
    name: 'go directive 与支持矩阵漂移',
    mutate(root) { replace(root, 'agent/go.mod', 'go 1.23', 'go 1.24'); },
    code: 'MATRIX_GO',
    path: 'docs/tech-summary/支持矩阵与兼容窗口.md',
    includes: ['Go', '1.24'],
  },
  {
    name: 'Worker Node engine 漂移且缺少对应矩阵声明',
    mutate(root) { changePackage(root, (value) => { value.engines.node = '>=25.0.0'; }); },
    code: 'NODE_ENGINE',
    path: 'worker/package.json',
    includes: ['>=24.0.0', '>=25.0.0'],
  },
  {
    name: 'workflow Java 与 POM 漂移',
    mutate(root) { replace(root, '.github/workflows/release-candidate.yml', "java-version: '21'", "java-version: '22'"); },
    code: 'WORKFLOW_JAVA_DRIFT',
    path: '.github/workflows/release-candidate.yml',
    includes: ['22', '21', '不一致'],
  },
  {
    name: 'workflow Node 不是 24',
    mutate(root) { replace(root, '.github/workflows/release-candidate.yml', "node-version: '24'", "node-version: '23'"); },
    code: 'WORKFLOW_NODE',
    path: '.github/workflows/release-candidate.yml',
    includes: ['node-version', '24', '23'],
  },
  {
    name: 'CI Node 矩阵声明漂移不能被 engines 声明代替',
    mutate(root) { replace(root, 'docs/tech-summary/支持矩阵与兼容窗口.md', 'Node.js 24 | setup-java', 'Node.js 23 | setup-java'); },
    code: 'MATRIX_CI_NODE',
    path: 'docs/tech-summary/支持矩阵与兼容窗口.md',
    includes: ['CI Node.js', '24', '不能代替'],
  },
  {
    name: 'CI Java 矩阵声明漂移不能读取无关裸版本',
    mutate(root) { replace(root, 'docs/tech-summary/支持矩阵与兼容窗口.md', 'Java 21；Node.js 24', 'Java 20；Node.js 24'); },
    code: 'MATRIX_CI_JAVA',
    path: 'docs/tech-summary/支持矩阵与兼容窗口.md',
    includes: ['CI Java', '21'],
  },
  {
    name: 'setup-java distribution 不是 Temurin',
    mutate(root) { replace(root, '.github/workflows/release-candidate.yml', 'distribution: temurin', 'distribution: corretto'); },
    code: 'JAVA_DISTRIBUTION',
    path: '.github/workflows/release-candidate.yml',
    includes: ['distribution', 'temurin', 'corretto'],
  },
];

for (const drift of VERSION_DRIFTS) {
  test(drift.name, (t) => {
    const root = fixture(t);
    drift.mutate(root);
    const result = verifyGovernanceInputs(root);
    assert.equal(result.ok, false);
    expectIssue(result, { ...drift, category: '版本' });
  });
}

test('支持矩阵按组件条目匹配，其他条目中的 Java 裸版本不能补位', (t) => {
  const root = fixture(t);
  replace(root, 'docs/tech-summary/支持矩阵与兼容窗口.md',
    '| Java | 21（LTS） | server/pom.xml 的 java.version |',
    '| JavaScript 示例 | 21 | 只是无关裸版本 |');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'MATRIX_JAVA', includes: ['Java', '21', '裸版本'] });
});

test('固定工具链行同时提及 CI 时仍按仓库证据锚点识别 Go 与 Node 声明', (t) => {
  const root = fixture(t);
  replace(root, 'docs/tech-summary/支持矩阵与兼容窗口.md',
    'agent/go.mod 的 go directive',
    'agent/go.mod 的 go directive；发行 CI 也复用此输入');
  replace(root, 'docs/tech-summary/支持矩阵与兼容窗口.md',
    'Worker 安装基线',
    'Worker 安装基线；release-candidate.yml workflow 同时固定 Node.js 24');
  const result = verifyGovernanceInputs(root);
  assert.equal(result.ok, true, JSON.stringify(result.diagnostics));
});

test('maven.compiler.release 是 Java release 的可接受来源', (t) => {
  const root = fixture(t);
  replace(root, 'server/pom.xml', '<java.version>21</java.version>', '<maven.compiler.release>21</maven.compiler.release>');
  const result = verifyGovernanceInputs(root);
  assert.equal(result.ok, true, JSON.stringify(result.diagnostics));
});

test('真正读取 setup action 的 with 映射，注释和其他步骤不算声明', () => {
  const parsed = parseWorkflowToolchain(`# node-version: '99'\nsteps:\n  - run: echo "java-version: 99"\n  - uses: actions/setup-node@abc # node-version: 98\n    with:\n      node-version: "24" # 真实输入\n`);
  assert.deepEqual(parsed, [{ action: 'node', line: 4, inputs: { 'node-version': '24' } }]);
});

test('Windows 开发者绝对路径包含盘符和用户目录诊断', (t) => {
  const root = fixture(t);
  changePackage(root, (value) => { value.devRoot = 'C:\\Users\\alice\\private-repo'; });
  const result = verifyGovernanceInputs(root);
  const issue = expectIssue(result, { code: 'LOCAL_ABSOLUTE_PATH', path: 'worker/package.json', category: '路径', includes: ['绝对路径', 'C:', 'Users', '仓库相对'] });
  assert.ok(issue.line > 0);
});

test('Linux /home 开发者绝对路径命中实际 go.mod 输入', (t) => {
  const root = fixture(t);
  replace(root, 'agent/go.mod', 'go 1.23', 'go 1.23\n\nreplace example.com/local => /home/alice/private-repo');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'LOCAL_ABSOLUTE_PATH', path: 'agent/go.mod', category: '路径', includes: ['/home/alice', '绝对路径'] });
});

test('macOS /Users 路径命中 XML 实际元素', (t) => {
  const root = fixture(t);
  replace(root, 'server/pom.xml', '</properties>', '<localPath>/Users/alice/private-repo</localPath></properties>');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'LOCAL_ABSOLUTE_PATH', path: 'server/pom.xml', category: '路径', includes: ['/Users/alice'] });
});

test('harness 子路径作为 source_files 输入会被阻断', (t) => {
  const root = fixture(t);
  replace(root, 'scripts/release/build-kit.py', '"docs/ops-manual", "worker/package.json"', '"docs/ops-manual", "harness/upstream", "worker/package.json"');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'LOCAL_UPSTREAM_PATH', path: 'scripts/release/build-kit.py', category: '路径', includes: ['harness/upstream', '本地上游输入路径'] });
});

test('ide 子路径作为 workflow path 输入会被阻断', (t) => {
  const root = fixture(t);
  replace(root, '.github/workflows/release-candidate.yml', 'persist-credentials: false', 'persist-credentials: false\n          path: ide/reference');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'LOCAL_UPSTREAM_PATH', path: '.github/workflows/release-candidate.yml', category: '路径', includes: ['ide/reference'] });
});

test('XML、Go、Python、YAML 注释路径及 JSON 中的裸目录名均不误报', (t) => {
  const root = fixture(t);
  replace(root, 'server/pom.xml', '</project>', '<!-- C:\\Users\\alice\\repo /Users/alice/repo source_files("harness/input") -->\n</project>');
  replace(root, 'agent/go.mod', 'go 1.23', 'go 1.23\n// /home/alice/repo ide/reference\n// C:\\Users\\alice\\repo');
  replace(root, 'worker/java-analysis/pom.xml', '</project>', '<!-- /Users/alice/repo harness/input -->\n</project>');
  replace(root, 'scripts/release/build-kit.py', '#!/usr/bin/env python3', '#!/usr/bin/env python3\n# /home/alice/repo source_files("harness/input", "ide/") C:\\Users\\alice');
  replace(root, '.github/workflows/release-candidate.yml', 'name: candidate', '# path: /Users/alice/repo\n# source_files("harness/input", "ide/reference") C:\\Users\\alice\nname: candidate');
  changePackage(root, (value) => { value.description = 'harness 和 ide 只是名称；.github/workflows 是合法路径'; });
  const result = verifyGovernanceInputs(root);
  assert.equal(result.ok, true, JSON.stringify(result.diagnostics, null, 2));
  expectNoIssue(result, 'LOCAL_ABSOLUTE_PATH');
  expectNoIssue(result, 'LOCAL_UPSTREAM_PATH');
});

test('路径扫描要求路径形态和用途，identity 等裸文本不会误报', () => {
  assert.deepEqual(findForbiddenInputPaths('worker/package.json', '{"description":"identity and harness and ide"}'), []);
  const findings = findForbiddenInputPaths('scripts/release/build-kit.py', 'for rel in source_files("harness"):\n    pass\n# source_files("ide/input")\n');
  assert.deepEqual(findings, [{ kind: 'local', path: 'harness', line: 1 }]);
});

test('未登记 npm name@version 给出完整坐标诊断', (t) => {
  const root = fixture(t);
  changePackage(root, (value) => { value.dependencies['fixture-package'] = '7.6.5'; });
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'UNREGISTERED_NPM', path: 'worker/package.json', category: '依赖', includes: ['fixture-package@7.6.5', 'upstream-components.md', '未'] });
});

test('上游文档中的 prerelease 或更长版本后缀不能冒充精确 npm/Maven 坐标', (t) => {
  const root = fixture(t);
  replace(root, 'docs/tech-summary/upstream-components.md',
    '@earendil-works/pi-coding-agent@1.4.0',
    '@earendil-works/pi-coding-agent@1.4.0-rc.1');
  replace(root, 'docs/tech-summary/upstream-components.md',
    'com.fasterxml.jackson.core:jackson-databind:2.18.5',
    'com.fasterxml.jackson.core:jackson-databind:2.18.5-security');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'UNREGISTERED_NPM', includes: ['@earendil-works/pi-coding-agent@1.4.0', '未'] });
  expectIssue(result, { code: 'UNREGISTERED_MAVEN', includes: ['com.fasterxml.jackson.core:jackson-databind:2.18.5', '未'] });
});

test('未登记 Maven 非测试依赖给出完整 GAV 诊断', (t) => {
  const root = fixture(t);
  replace(root, 'worker/java-analysis/pom.xml', '<version>2.18.5</version>', '<version>2.18.6</version>');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'UNREGISTERED_MAVEN', path: 'worker/java-analysis/pom.xml', category: '依赖', includes: ['com.fasterxml.jackson.core:jackson-databind:2.18.6', 'upstream-components.md'] });
});

test('Maven 短坐标与明确 version 在同一 Markdown 行时接受', (t) => {
  const root = fixture(t);
  replace(root, 'docs/tech-summary/upstream-components.md',
    'com.fasterxml.jackson.core:jackson-databind:2.18.5',
    'com.fasterxml.jackson.core:jackson-databind，明确 version=2.18.5');
  const result = verifyGovernanceInputs(root);
  assert.equal(result.ok, true, JSON.stringify(result.diagnostics));
});

test('Maven 短坐标和版本跨行不算明确登记', (t) => {
  const root = fixture(t);
  replace(root, 'docs/tech-summary/upstream-components.md',
    'com.fasterxml.jackson.core:jackson-databind:2.18.5',
    'com.fasterxml.jackson.core:jackson-databind |\n| 其他行单独写着 version=2.18.5');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'UNREGISTERED_MAVEN', includes: ['同一 Markdown 行', '2.18.5'] });
});

test('缺少组包清单项时指出具体项目和结构位置', (t) => {
  const root = fixture(t);
  replace(root, 'scripts/release/build-kit.py', '"LICENSE", "SECURITY.md", "CONTRIBUTING.md", "README.md",', '"LICENSE", "SECURITY.md.bak", "CONTRIBUTING.md", "README.md",');
  replace(root, 'scripts/release/build-kit.py', 'def main():\n    stage = Path("stage")', 'def main():\n    UNUSED = "SECURITY.md"\n    stage = Path("stage")');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'MISSING_PACKAGE_SPEC', path: 'scripts/release/build-kit.py', category: '组包', includes: ['SECURITY.md', 'source_files', '其他区域'] });
});

test('缺少 .pem 守卫不会被 .env 与 .key 守卫掩盖', (t) => {
  const root = fixture(t);
  replace(root, 'scripts/release/build-kit.py', '{".pem", ".key"}', '{".key"}');
  const result = verifyGovernanceInputs(root);
  expectIssue(result, { code: 'PEM_GUARD', path: 'scripts/release/build-kit.py', category: '组包', includes: ['.pem', 'raise'] });
  expectNoIssue(result, 'ENV_GUARD');
  expectNoIssue(result, 'KEY_GUARD');
});

test('敏感材料判断没有 raise 时三类守卫全部失败', (t) => {
  const root = fixture(t);
  replace(root, 'scripts/release/build-kit.py', 'raise ValueError("发行输入出现本地运行材料：" + str(rel))', 'print("未阻断敏感材料")');
  const result = verifyGovernanceInputs(root);
  for (const code of ['ENV_GUARD', 'PEM_GUARD', 'KEY_GUARD']) expectIssue(result, { code, category: '组包', includes: ['raise'] });
});

test('遍历区域之外的同形 sensitive guard 不算有效守卫', (t) => {
  const root = fixture(t);
  replace(root, 'scripts/release/build-kit.py',
    '    for rel in source_files(',
    '    if rel.name in (".env",) or rel.suffix in {".pem", ".key"}:\n        raise ValueError("位置错误的守卫")\n    for rel in source_files(');
  replace(root, 'scripts/release/build-kit.py',
    '        if rel.name in (".env",) or rel.suffix in {".pem", ".key"}:\n            raise ValueError("发行输入出现本地运行材料：" + str(rel))\n',
    '');
  const result = verifyGovernanceInputs(root);
  for (const code of ['ENV_GUARD', 'PEM_GUARD', 'KEY_GUARD']) expectIssue(result, { code, category: '组包' });
});

test('一次聚合多类错误，不因首个文档错误停止后续检查', (t) => {
  const root = fixture(t);
  write(root, 'README.md', '');
  changePackage(root, (value) => { value.dependencies['fixture-package'] = '7.6.5'; });
  changePackage(root, (value) => { value.devRoot = 'D:\\Users\\alice\\repo'; });
  replace(root, 'scripts/release/build-kit.py', '{".pem", ".key"}', '{".key"}');
  const result = verifyGovernanceInputs(root);
  for (const code of ['EMPTY_DOCUMENT', 'UNREGISTERED_NPM', 'LOCAL_ABSOLUTE_PATH', 'PEM_GUARD']) expectIssue(result, { code });
  const output = formatDiagnostics(result.diagnostics);
  assert.match(output, /【文档】/);
  assert.match(output, /【路径】/);
  assert.match(output, /【依赖】/);
  assert.match(output, /【组包】/);
  assert.match(output, /README\.md：/);
});

test('直接执行判定兼容平台绝对路径和前向斜杠，import 路径不触发 CLI', () => {
  const current = fileURLToPath(import.meta.url).replace(/\.test\.mjs$/, '.mjs');
  assert.equal(isDirectExecution(new URL('./verify-governance-inputs.mjs', import.meta.url).href, current), true);
  assert.equal(isDirectExecution(new URL('./verify-governance-inputs.mjs', import.meta.url).href, current.replaceAll('\\', '/')), true);
  assert.equal(isDirectExecution(new URL('./verify-governance-inputs.mjs', import.meta.url).href, undefined), false);
  assert.ok(REQUIRED_DOCUMENTS.every((relative) => !path.isAbsolute(relative)));
});
