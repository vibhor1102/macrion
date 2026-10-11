// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const Module = require('node:module');
const {readProject} = require('../src/project');
const endpoint = {name: 'Test phone', host: '127.0.0.1', port: 4321, fingerprint: '1'.repeat(64)};
const initial = {protocol: 1, id: '00000000-0000-4000-8000-000000000000', revision: 1, source: '# first\n', resources: {name: 'Test', imageTargets: []}, images: {}};
const disposable = () => ({dispose() {}});
const file = fsPath => ({scheme: 'file', fsPath});
const settle = () => new Promise(resolve => setTimeout(resolve, 15));

async function harness(t) {
    const home = await fs.mkdtemp(path.join(os.tmpdir(), 'macrion-sidebar-'));
    t.after(() => fs.rm(home, {recursive: true, force: true}));
    const state = new Map(), secrets = new Map(), commands = new Map(), calls = [], messages = [], intervals = new Map();
    let receiver, provider, completionProvider, view, remote = structuredClone(initial), editorOpen = false, uploads = 0, reachable = true;
    const vscode = {
        EventEmitter: class { constructor() { this.event = () => disposable(); } fire() {} dispose() {} },
        TreeItem: class { constructor(label) { this.label = label; } }, TreeItemCollapsibleState: {None: 0},
        ThemeIcon: class {}, RelativePattern: class {}, Uri: {file},
        languages: {registerCompletionItemProvider: (_selector, value) => { completionProvider = value; return disposable(); }},
        CompletionItem: class {constructor(label) {this.label = label;}}, CompletionItemKind: {Value: 12},
        Range: class {constructor(start, end) {this.start = start; this.end = end;}},
        commands: {registerCommand(name, fn) { commands.set(name, fn); return disposable(); },
            async executeCommand(name, ...args) { calls.push({command: name, args}); return commands.get(name)?.(...args); }},
        window: {
            createOutputChannel: () => ({...disposable(), appendLine() {}}),
            createTreeView: (id, options) => { assert.equal(id, 'macrion.macros'); provider = options.treeDataProvider; view = {...disposable(), visible: true, onDidChangeVisibility: () => disposable()}; return view; },
            showInformationMessage: async text => { messages.push(text); }, showWarningMessage: async text => messages.push(text), showErrorMessage: async text => messages.push(text),
            showTextDocument: async document => { vscode.window.activeTextEditor = {document}; },
        },
        workspace: {textDocuments: [], workspaceFolders: [], name: 'Test window',
            getConfiguration: () => ({get: (_key, fallback) => fallback}),
            getWorkspaceFolder: uri => vscode.workspace.workspaceFolders.find(folder => uri.fsPath.startsWith(folder.uri.fsPath + path.sep)),
            onDidSaveTextDocument: () => disposable(), onDidChangeTextDocument: () => disposable(),
            createFileSystemWatcher: () => ({...disposable(), onDidChange: () => disposable(), onDidCreate: () => disposable(), onDidDelete: () => disposable()}),
            openTextDocument: async uri => ({uri, isDirty: false}),
        },
    };
    const context = {extensionPath: path.resolve(__dirname, '..'), subscriptions: [],
        globalState: {get: key => state.get(key), update: async (key, value) => state.set(key, value)},
        secrets: {get: async key => secrets.get(key), store: async (key, value) => secrets.set(key, value), delete: async key => secrets.delete(key)},
    };
    const request = async (_endpoint, _token, method, route, body) => {
        calls.push({method, route});
        if (!reachable) throw Object.assign(Error('Phone unavailable'), {status: 503});
        if (route === '/v1/macros') return {protocol: 1, macros: [{id: remote.id, name: remote.resources.name, revision: remote.revision}]};
        assert.equal(route, `/v1/macros/${initial.id}`);
        if (method === 'GET') return structuredClone(remote);
        assert.equal(method, 'PUT');
        if (editorOpen) throw Object.assign(Error("Close this macro's phone editor before synchronizing"), {status: 409});
        if (body.revision !== remote.revision) throw Object.assign(Error('Saved version changed'), {status: 409});
        uploads++; remote = {...body, revision: remote.revision + 1}; return {revision: remote.revision};
    };
    function start() {
        const loader = Module._load, interval = global.setInterval;
        Module._load = function(name, parent, ...rest) {
            if (parent?.filename.endsWith('/src/extension.js')) {
                if (name === 'vscode') return vscode;
                if (name === 'node:os') return {...os, homedir: () => home};
                if (name === './client') return {request};
                if (name === './receiver') return {identity: async () => ({}), startReceiver: async options => { receiver = options; return {port: 1234, ...disposable()}; }};
            }
            return loader.call(this, name, parent, ...rest);
        };
        global.setInterval = (fn, ms) => { intervals.set(ms, fn); return interval(fn, ms); };
        try { delete require.cache[require.resolve('../src/extension')]; require('../src/extension').activate(context); }
        finally { Module._load = loader; global.setInterval = interval; }
    }
    start();
    t.after(() => context.subscriptions.forEach(item => item.dispose()));
    await settle();
    return {home, state, calls, messages, commands, vscode, intervals,
        get provider() { return provider; }, get completionProvider() { return completionProvider; },
        get view() { return view; }, get uploads() { return uploads; }, get remote() { return remote; },
        updatePhone(source) { remote = {...remote, source, revision: remote.revision + 1}; },
        editorOpen(value) { editorOpen = value; },
        async pair() { await receiver.connected(endpoint, 'test-token'); await settle(); },
        async restartOffline() {
            context.subscriptions.forEach(item => item.dispose());
            context.subscriptions = []; intervals.clear(); reachable = false;
            start(); await settle();
        },
    };
}

test('pairing reveals sidebar/catalog without downloading; selection opens managed folder', async t => {
    const h = await harness(t); await h.pair();
    assert.ok(h.calls.some(call => call.command === 'workbench.view.extension.macrion'));
    assert.ok(h.messages.some(text => /Select a macro/.test(text)));
    assert.deepEqual(h.calls.filter(call => call.method).map(call => call.route), ['/v1/macros']);
    await assert.rejects(fs.stat(path.join(h.home, '.Macrion')), {code: 'ENOENT'});
    const [macro] = h.provider.getChildren();
    await h.commands.get('macrion.openMacro')(macro);
    const open = h.calls.find(call => call.command === 'vscode.openFolder');
    assert.ok(open.args[0].fsPath.startsWith(path.join(h.home, '.Macrion') + path.sep));
    assert.deepEqual(open.args[1], {forceReuseWindow: true});
    assert.equal((await readProject(open.args[0].fsPath)).payload.source, initial.source);
    assert.equal(h.uploads, 0);
});
test('resource completion uses local unsaved declarations offline without syncing or touching Python', async t => {
    const h = await harness(t); await h.pair();
    await h.commands.get('macrion.openMacro')(h.provider.getChildren()[0]);
    const root = h.calls.find(call => call.command === 'vscode.openFolder').args[0].fsPath;
    h.vscode.workspace.workspaceFolders = [{uri: file(root)}];
    let resourceDraft = JSON.stringify({imageTargets: [{id: 'img1', name: 'Start battle'}]});
    h.vscode.workspace.textDocuments = [{uri: file(path.join(root, 'resources.json')), isDirty: true, getText: () => resourceDraft}];
    await h.restartOffline();
    const source = "macro.detect_image('Sta')";
    const document = {uri: file(path.join(root, 'program.py')), getText: () => source,
        offsetAt: value => value.character, positionAt: character => ({line: 0, character})};
    const token = {isCancellationRequested: false}, position = {character: source.indexOf("')")};
    const [item] = await h.completionProvider.provideCompletionItems(document, position, token);
    assert.equal(item.label.label, 'Start battle');
    assert.equal(item.insertText, "img1'");
    resourceDraft = '{ unfinished';
    assert.equal(await h.completionProvider.provideCompletionItems(document, position, token), undefined);
    assert.equal((await readProject(root)).payload.source, initial.source);
    assert.deepEqual((await readProject(root)).payload.resources, initial.resources);
    assert.equal(h.uploads, 0);
});
test('activation upgrades an existing open macro offline without changing local work or uploading', async t => {
    const h = await harness(t); await h.pair();
    await h.commands.get('macrion.openMacro')(h.provider.getChildren()[0]);
    const root = h.calls.find(call => call.command === 'vscode.openFolder').args[0].fsPath;
    await fs.unlink(path.join(root, '.macrion/typings/__builtins__.pyi'));
    await fs.writeFile(path.join(root, '.macrion/typings/macrion/__init__.pyi'), '# outdated');
    await fs.writeFile(path.join(root, 'program.py'), 'macro.sleep(2)\n');
    const before = await readProject(root);
    h.vscode.workspace.workspaceFolders = [{uri: file(root)}];
    h.vscode.workspace.textDocuments = [{uri: file(path.join(root, 'program.py')), isDirty: true}];
    await h.restartOffline();
    assert.match(await fs.readFile(path.join(root, '.macrion/typings/__builtins__.pyi'), 'utf8'), /macro: _MacrionMacro/);
    assert.equal(await fs.readFile(path.join(root, '.macrion/typings/macrion/__init__.pyi'), 'utf8'),
        await fs.readFile(path.join(__dirname, '../typings/macrion/__init__.pyi'), 'utf8'));
    assert.deepEqual(await readProject(root), before);
    assert.equal(h.uploads, 0);
});
test('live pull protects drafts, applies phone saves, avoids upload echo and retries editor lock', async t => {
    const h = await harness(t); await h.pair();
    const [macro] = h.provider.getChildren();
    await h.commands.get('macrion.openMacro')(macro);
    const root = h.calls.find(call => call.command === 'vscode.openFolder').args[0].fsPath;
    h.vscode.workspace.workspaceFolders = [{uri: file(root)}];
    // Selecting an already-open folder attaches its watcher without reloading VS Code.
    await h.commands.get('macrion.openMacro')(macro);
    const draft = {uri: file(path.join(root, 'program.py')), isDirty: true};
    h.vscode.workspace.textDocuments = [draft]; h.updatePhone('# phone save\n');
    await h.intervals.get(15000)();
    assert.equal((await readProject(root)).payload.source, initial.source);
    assert.match(h.view.message, /Changes on both devices/);
    draft.isDirty = false;
    await h.intervals.get(15000)();
    assert.equal((await readProject(root)).payload.source, '# phone save\n');
    await h.commands.get('macrion.sync')(); assert.equal(h.uploads, 0);
    await fs.writeFile(path.join(root, 'program.py'), '# computer save\n');
    h.editorOpen(true); await h.commands.get('macrion.sync')();
    assert.match(h.view.message, /Waiting for phone editor/);
    h.editorOpen(false); await h.intervals.get(10000)(); await settle();
    assert.equal(h.uploads, 1); assert.equal(h.remote.source, '# computer save\n');
    // Actual conflicting saved versions must stay intact on both devices.
    await fs.writeFile(path.join(root, 'program.py'), '# new local\n'); h.updatePhone('# new phone\n');
    await h.intervals.get(15000)(); await h.commands.get('macrion.sync')();
    assert.equal((await readProject(root)).payload.source, '# new local\n');
    assert.equal(h.remote.source, '# new phone\n'); assert.equal(h.uploads, 1);
    assert.match(h.view.message, /Conflict/);
});
