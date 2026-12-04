#!/usr/bin/env node
'use strict';

// 生成云托管源码构建上下文：只复制构建必需的源码/SQL/部署文件。
// 一律用 Node 读写：PowerShell 5.1 按 GBK 解码 UTF-8 会破坏中文与引号。

const fs = require('fs');
const os = require('os');
const path = require('path');

const repoRoot = path.resolve(__dirname, '..', '..');
const outDir = process.argv[2]
    ? path.resolve(process.argv[2])
    : path.join(os.tmpdir(), 'ai-cs-allinone');

const MODULES = [
    'ai-cs-common', 'ai-cs-api', 'ai-cs-gateway', 'ai-cs-base-service',
    'ai-cs-knowledge', 'ai-cs-agent', 'ai-cs-workorder', 'ai-cs-websocket',
    'ai-cs-job', 'ai-cs-open', 'ai-cs-ops'
];
const SKIP_DIRS = new Set([
    'node_modules', 'dist', 'target', '.git', '.idea', '.vscode',
    '.codebuddy', '.backup-before-strip-20260916', 'logs', 'uploads'
]);
const SKIP_EXT = new Set(['.class', '.dumpstream', '.lst', '.log']);

function must(p, label) {
    if (!fs.existsSync(p)) {
        console.error('[stage] 缺少构建输入：' + label + ' → ' + p);
        process.exit(1);
    }
}

function copyDir(src, dest) {
    fs.cpSync(src, dest, {
        recursive: true,
        filter: (p) => {
            const base = path.basename(p);
            if (SKIP_DIRS.has(base)) return false;
            const ext = path.extname(base);
            return !SKIP_EXT.has(ext);
        }
    });
}

must(path.join(repoRoot, 'pom.xml'), 'pom.xml');
for (const m of MODULES) must(path.join(repoRoot, m, 'pom.xml'), m + '/pom.xml');
must(path.join(repoRoot, 'ai-cs-frontend', 'package.json'), 'frontend/package.json');
must(path.join(repoRoot, 'docs', 'database', 'init.sql'), 'docs/database/init.sql');
for (const f of ['Dockerfile.allinone', 'nginx-allinone.conf', 'allinone-entrypoint.sh', 'maven-settings.xml']) {
    must(path.join(__dirname, f), 'deploy/cloudbase/' + f);
}

fs.rmSync(outDir, { recursive: true, force: true });
fs.mkdirSync(outDir, { recursive: true });

fs.copyFileSync(path.join(repoRoot, 'pom.xml'), path.join(outDir, 'pom.xml'));
for (const m of MODULES) {
    fs.mkdirSync(path.join(outDir, m), { recursive: true });
    copyDir(path.join(repoRoot, m), path.join(outDir, m));
}
fs.mkdirSync(path.join(outDir, 'ai-cs-frontend'), { recursive: true });
copyDir(path.join(repoRoot, 'ai-cs-frontend'), path.join(outDir, 'ai-cs-frontend'));

const seedDir = path.join(outDir, 'seed');
fs.mkdirSync(seedDir, { recursive: true });
fs.copyFileSync(path.join(repoRoot, 'docs', 'database', 'init.sql'), path.join(seedDir, '01-init.sql'));
const migDir = path.join(repoRoot, 'docs', 'database', 'migration');
if (fs.existsSync(migDir)) {
    for (const f of fs.readdirSync(migDir).filter((x) => x.endsWith('.sql')).sort()) {
        fs.copyFileSync(path.join(migDir, f), path.join(seedDir, '02-' + f));
    }
}

fs.copyFileSync(path.join(__dirname, 'Dockerfile.allinone'), path.join(outDir, 'Dockerfile'));
fs.copyFileSync(path.join(__dirname, 'nginx-allinone.conf'), path.join(outDir, 'nginx-allinone.conf'));
fs.copyFileSync(path.join(__dirname, 'maven-settings.xml'), path.join(outDir, 'maven-settings.xml'));
const entry = fs.readFileSync(path.join(__dirname, 'allinone-entrypoint.sh'), 'utf8').replace(/\r\n/g, '\n');
const quotes = (entry.match(/"/g) || []).length;
if (quotes % 2 !== 0) {
    console.error('[stage] 启动脚本双引号不成对（' + quotes + ' 个），已中止');
    process.exit(1);
}
fs.writeFileSync(path.join(outDir, 'allinone-entrypoint.sh'), entry, 'utf8');

const sizeMb = Math.round((function walk(dir) {
    return fs.readdirSync(dir, { withFileTypes: true }).reduce((sum, e) => {
        const p = path.join(dir, e.name);
        return sum + (e.isDirectory() ? walk(p) : fs.statSync(p).size);
    }, 0);
})(outDir) / 1024 / 1024);

console.log(outDir);
console.log('构建上下文大小：' + sizeMb + ' MB');
