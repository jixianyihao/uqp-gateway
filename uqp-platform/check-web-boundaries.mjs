// Run from either web project after pnpm install. CI installs one project per matrix job.
import { createRequire } from 'node:module';
import { dirname, isAbsolute, join, relative, resolve, sep } from 'node:path';

const root = import.meta.dirname;
const apps = ['uqp-console/web', 'uqp-workspace/web'];
const require = createRequire(import.meta.url);
const ts = require(require.resolve('typescript', { paths: apps.map(app => join(root, app)) }));
const views = new Set(['react', 'react-dom', '@uqp/ui']);
const browserIO = new Set(['fetch', 'XMLHttpRequest', 'WebSocket', 'EventSource', 'sendBeacon',
  'localStorage', 'sessionStorage', 'indexedDB', 'caches']);

function report(file, message) {
  console.error(`${file}  ${message}`);
  process.exitCode = 1;
}

function moduleSpecifier(node) {
  if (ts.isImportDeclaration(node) || ts.isExportDeclaration(node)) return node.moduleSpecifier;
  if (ts.isImportTypeNode(node)) return node.argument.literal;
  if (ts.isExternalModuleReference(node)) return node.expression;
  if (ts.isCallExpression(node) && (node.expression.kind === ts.SyntaxKind.ImportKeyword ||
      (ts.isIdentifier(node.expression) && node.expression.text === 'require'))) return node.arguments[0];
}

function browserApi(node) {
  if (ts.isIdentifier(node)) return node.text;
  if (ts.isElementAccessExpression(node) && ts.isStringLiteralLike(node.argumentExpression)) {
    return node.argumentExpression.text;
  }
}

for (const project of [...apps, 'uqp-ui']) {
  const src = join(root, project, 'src');
  const ui = project === 'uqp-ui';
  const consoleApp = project === 'uqp-console/web';
  const pkg = require(join(root, project, 'package.json'));

  function checkPackage(name, test) {
    const app = /^(?:@uqp\/|uqp-)(workspace|console)(?:-web)?$/.exec(name)?.[1];
    if (app && project !== `uqp-${app}/web`) {
      return 'Applications must not import each other or be imported by @uqp/ui';
    }
    if (consoleApp && /^(monaco-editor($|-)|@monaco-editor\/|react-monaco-editor$)/.test(name)) {
      return 'Monaco belongs in Workspace only';
    }
    if (ui && !test && !views.has(name)) return '@uqp/ui may only depend on React and its own components';
  }

  function checkImport(file, specifier, test) {
    if (!ts.isStringLiteralLike(specifier)) {
      if (!test) return 'Use a literal module path so the frontend boundary can be checked';
      return;
    }
    const path = specifier.text.replaceAll('\\', '/').split(/[?#]/, 1)[0];
    if (path.startsWith('.') || isAbsolute(path)) {
      const target = relative(src, resolve(dirname(file), path));
      if (isAbsolute(target) || target === '..' || target.startsWith('..' + sep)) {
        return `Import outside ${project}/src (use @uqp/ui for shared views): ${path}`;
      }
      return;
    }
    const name = path.split('/').slice(0, path.startsWith('@') ? 2 : 1).join('/');
    const error = checkPackage(name, test);
    if (error) return `${error}: ${path}`;
  }

  for (const group of [pkg.dependencies, pkg.peerDependencies, pkg.optionalDependencies]) {
    for (const name of Object.keys(group ?? {})) {
      const error = checkPackage(name, false);
      if (error) report(`${project}/package.json`, `${error}: ${name}`);
    }
  }

  const files = ts.sys.readDirectory(src, ['.ts', '.tsx', '.js', '.jsx', '.mts', '.mjs', '.cts', '.cjs']);
  if (!files.length) report(project, 'No frontend sources found');
  for (const file of files) {
    const test = /(?:^|\/)__tests__\/|\.(?:test|spec)\.[^.]+$/.test(file.replaceAll('\\', '/'));
    const source = ts.createSourceFile(file, ts.sys.readFile(file), ts.ScriptTarget.Latest);
    function fail(node, message) {
      const { line, character } = source.getLineAndCharacterOfPosition(node.getStart(source));
      report(`${relative(root, file)}:${line + 1}:${character + 1}`, message);
    }
    function visit(node) {
      // Catalogs are reached through Trino. Spark is submitted separately by Workspace.
      // Keep legacy backend records readable without reintroducing proxy controls in either app.
      if (!test && !ui && (ts.isStringLiteralLike(node) || ts.isTemplateHead(node) || ts.isJsxText(node)) &&
          /\/api\/v1\/adapter-(?:caps|groups)\b|\b(?:DB|Spark)\s*Proxy\b|直连 DB 通用/i.test(node.text)) {
        fail(node, 'Retired proxy in an active UI. Use Trino catalogs or the Workspace Spark submission path.');
      }
      const specifier = moduleSpecifier(node);
      if (specifier) {
        const error = checkImport(file, specifier, test);
        if (error) fail(specifier, error);
      }
      if (ui && !test) {
        const api = browserApi(node);
        if (browserIO.has(api)) fail(node, `Keep ${api} in the application and pass data or callbacks to @uqp/ui`);
      }
      ts.forEachChild(node, visit);
    }
    visit(source);
  }
}
