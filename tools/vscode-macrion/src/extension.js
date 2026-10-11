// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const vscode = require('vscode');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const {Bonjour} = require('bonjour-service');
const {request} = require('./client');
const {identity, startReceiver} = require('./receiver');
const {createProject, readProject, writeConnection} = require('./project');

function activate(context) {
    const output = vscode.window.createOutputChannel('Macrion');
    const status = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Left, 20);
    status.command = 'macrion.connection'; status.name = 'Macrion phone connection';
    status.text = '$(device-mobile) Macrion'; status.tooltip = 'Starting nearby phone discovery…'; status.show();
    const queues = new Map(), pending = new Set(), timers = new Map(), watchers = new Map();
    let discovering, lastDiscovery = 0;
    const setStatus = (text, detail = '') => { status.text = `$(device-mobile) Macrion: ${text}`; status.tooltip = detail; };
    const storedEndpoint = () => context.globalState.get('phone');
    const secretKey = pin => `macrion.phone.${pin}`;
    let receiver, disposed = false, online = false, checking = false, awaitingApproval = false;

    async function discover(endpoint) {
        if (discovering) return discovering;
        if (Date.now() - lastDiscovery < 30000) return endpoint;
        lastDiscovery = Date.now();
        discovering = new Promise(resolve => {
            let bonjour, browser, finished = false;
            const done = value => { if (finished) return; finished = true; clearTimeout(timer); browser?.stop(); bonjour?.destroy(); resolve(value); };
            const timer = setTimeout(() => done(endpoint), 4000);
            try {
                bonjour = new Bonjour({}, () => done(endpoint));
                browser = bonjour.find({type: 'macrion'}, service => {
                    // Discovery locates a remembered identity; the TLS pin still authenticates it.
                    if (service.txt?.fingerprint !== endpoint.fingerprint) return;
                    const host = service.addresses?.find(address => /^\d+\.\d+\.\d+\.\d+$/.test(address));
                    if (host) done({...endpoint, host, port: service.port});
                });
            } catch { done(endpoint); }
        }).finally(() => { discovering = undefined; });
        return discovering;
    }
    async function call(method, route, body, fingerprint) {
        let endpoint = storedEndpoint();
        if (!endpoint || (fingerprint && endpoint.fingerprint !== fingerprint)) throw Error('On your phone, open Connect computer and select this VS Code window.');
        const token = await context.secrets.get(secretKey(endpoint.fingerprint));
        if (!token) throw Error('Connect from your phone first.');
        try { return await request(endpoint, token, method, route, body); }
        catch (error) {
            if (error.status || /certificate/.test(error.message)) throw error;
            endpoint = await discover(endpoint);
            const value = await request(endpoint, token, method, route, body);
            await context.globalState.update('phone', endpoint);
            return value;
        }
    }
    async function connectionMenu() {
        const action = await vscode.window.showQuickPick([
            {label: 'Download macro', command: 'macrion.open'},
            {label: 'Sync saved files', command: 'macrion.sync'},
            {label: 'Forget phone', command: 'macrion.forget'},
        ], {title: storedEndpoint()?.name ? `Macrion · ${storedEndpoint().name}` : 'Connect from your phone: Python → More → Connect computer'});
        if (action) await vscode.commands.executeCommand(action.command);
    }
    async function projectRoot(uri) {
        const workspace = uri && vscode.workspace.getWorkspaceFolder(uri);
        if (workspace?.uri.scheme !== 'file') return;
        let directory = path.dirname(uri.fsPath);
        while (directory === workspace.uri.fsPath || directory.startsWith(workspace.uri.fsPath + path.sep)) {
            try { if ((await fs.stat(path.join(directory, '.macrion/connection.json'))).isFile()) return directory; } catch {}
            const parent = path.dirname(directory); if (parent === directory) break; directory = parent;
        }
    }
    async function currentRoot() {
        const active = await projectRoot(vscode.window.activeTextEditor?.document.uri);
        if (active) return active;
        const folders = vscode.workspace.workspaceFolders || [];
        for (const folder of folders) {
            if (folder.uri.scheme !== 'file') continue;
            try { await fs.stat(path.join(folder.uri.fsPath, '.macrion/connection.json')); return folder.uri.fsPath; } catch {}
        }
        throw Error('Open a downloaded Macrion macro folder first.');
    }
    function sync(root, manual = false) {
        const previous = queues.get(root) || Promise.resolve();
        const operation = previous.catch(() => {}).then(async () => {
            const dirty = vscode.workspace.textDocuments.some(document => document.isDirty && document.uri.scheme === 'file' && document.uri.fsPath.startsWith(root + path.sep));
            if (dirty) { pending.add(root); setStatus('Unsaved changes', 'Save your local files before syncing.'); return; }
            setStatus('Syncing');
            const {config, payload} = await readProject(root);
            const result = await call('PUT', `/v1/macros/${config.id}`, payload, config.fingerprint);
            if (!Number.isSafeInteger(result.revision) || result.revision <= config.revision) throw Error('Invalid phone revision.');
            await writeConnection(root, {...config, revision: result.revision});
            pending.delete(root); setStatus('Synced', `Revision ${result.revision}. Applies on next Play.`);
        }).catch(error => {
            setStatus(error.status === 409 ? 'Conflict' : 'Pending', error.message);
            output.appendLine(`Sync: ${error.message}`);
            // Conflicts and malformed documents need author action; reconnect only for transport failures.
            if (!error.status && /ECONN|EHOST|ENET|timed out|socket|offline/i.test(error.message)) pending.add(root);
            else pending.delete(root);
            if (manual) vscode.window.showErrorMessage(error.message);
        }).finally(() => { if (queues.get(root) === operation) queues.delete(root); });
        queues.set(root, operation);
        return operation;
    }
    function schedule(root) {
        if (!vscode.workspace.getConfiguration('macrion').get('syncOnSave', true)) return;
        clearTimeout(timers.get(root));
        timers.set(root, setTimeout(() => { timers.delete(root); void sync(root); }, 500));
    }
    function watch(root) {
        if (watchers.has(root)) return;
        const watcher = vscode.workspace.createFileSystemWatcher(new vscode.RelativePattern(root, '{program.py,resources.json,images/**}'));
        for (const event of ['onDidChange', 'onDidCreate', 'onDidDelete']) context.subscriptions.push(watcher[event](() => schedule(root)));
        watchers.set(root, watcher); context.subscriptions.push(watcher);
    }
    async function open() {
        const result = await call('GET', '/v1/macros');
        const selected = await vscode.window.showQuickPick(result.macros.map(macro => ({label: macro.name, description: `Revision ${macro.revision}`, id: macro.id})), {title: 'Download a Macrion macro'});
        if (!selected) return;
        const parent = await vscode.window.showOpenDialog({canSelectFiles: false, canSelectFolders: true, canSelectMany: false, title: 'Choose parent folder for a new macro project'});
        if (!parent?.length || parent[0].scheme !== 'file') return;
        const document = await call('GET', `/v1/macros/${selected.id}`);
        const typings = await fs.readFile(path.join(context.extensionPath, 'typings/macrion/__init__.pyi'), 'utf8');
        const root = await createProject(parent[0].fsPath, document, storedEndpoint(), typings);
        // Adding a folder avoids losing other open work or requiring an OS-level helper.
        vscode.workspace.updateWorkspaceFolders(vscode.workspace.workspaceFolders?.length || 0, 0, {uri: vscode.Uri.file(root)});
        watch(root);
        await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(vscode.Uri.file(path.join(root, 'program.py'))));
        setStatus('Synced', 'Install Microsoft’s Python and Pylance extensions for completion and checking.');
    }
    function command(name, action) {
        context.subscriptions.push(vscode.commands.registerCommand(name, async () => { try { await action(); } catch (error) { setStatus('Disconnected', error.message); vscode.window.showErrorMessage(error.message); } }));
    }
    command('macrion.connection', connectionMenu);
    command('macrion.open', open);
    command('macrion.sync', async () => sync(await currentRoot(), true));
    command('macrion.forget', async () => {
        const endpoint = storedEndpoint();
        if (endpoint) await context.secrets.delete(secretKey(endpoint.fingerprint));
        await context.globalState.update('phone', undefined); pending.clear(); online = false;
        setStatus('Ready', 'On the phone: Connect computer → select this VS Code window.');
    });
    context.subscriptions.push(vscode.workspace.onDidSaveTextDocument(async document => { const root = await projectRoot(document.uri); if (root) { watch(root); schedule(root); } }));
    context.subscriptions.push(vscode.workspace.onDidChangeTextDocument(async event => { if (await projectRoot(event.document.uri)) setStatus('Unsaved changes'); }));
    const retry = setInterval(() => { for (const root of pending) if (!queues.has(root) && vscode.workspace.getConfiguration('macrion').get('syncOnSave', true)) void sync(root); }, 10000);
    const heartbeat = setInterval(async () => {
        if (checking || disposed || awaitingApproval || !storedEndpoint()) return;
        checking = true;
        try {
            await call('GET', '/v1/status');
            if (!online) setStatus('Connected', storedEndpoint().name);
            online = true;
        } catch (error) { online = false; setStatus('Disconnected', `${error.message} Saved files stay on this computer.`); }
        finally { checking = false; }
    }, 15000);
    context.subscriptions.push(status, output, {dispose: () => { disposed = true; receiver?.dispose(); clearInterval(heartbeat); clearInterval(retry); for (const timer of timers.values()) clearTimeout(timer); }});
    // Startup activation makes the computer discoverable without clicking the status item.
    void identity(context.secrets).then(credentials => startReceiver({
        credentials, name: `VS Code · ${os.hostname()} · ${vscode.workspace.name || 'Macrion'}`.slice(0, 60),
        approve: async endpoint => {
            awaitingApproval = true;
            setStatus('Approval requested', `${endpoint.name} · ${endpoint.host}`);
            return await vscode.window.showInformationMessage(`Connect ${endpoint.name} (${endpoint.host}) to Macrion?`, 'Accept', 'Reject') === 'Accept';
        },
        settled: () => {
            awaitingApproval = false;
            if (disposed) return;
            if (status.text.endsWith('Approval requested')) setStatus(online ? 'Connected' : 'Ready',
                online ? storedEndpoint()?.name : 'On the phone: Connect computer → select this VS Code window.');
        },
        connected: async (endpoint, token) => {
            if (disposed) return;
            await context.secrets.store(secretKey(endpoint.fingerprint), token);
            await context.globalState.update('phone', endpoint);
            online = true; setStatus('Connected', endpoint.name);
        },
        onError: error => output.appendLine(`Connection: ${error.message}`),
    })).then(value => {
        receiver = value;
        if (disposed) value.dispose();
        else {
            if (!online) setStatus('Ready', 'On the phone: Connect computer → select this VS Code window.');
            output.appendLine(`Discoverable on the local network as VS Code · ${os.hostname()} (port ${value.port}).`);
        }
    }).catch(error => { if (!disposed) { setStatus('Unavailable', error.message); output.appendLine(`Discovery: ${error.message}`); } });
    for (const folder of vscode.workspace.workspaceFolders || []) if (folder.uri.scheme === 'file') {
        void fs.stat(path.join(folder.uri.fsPath, '.macrion/connection.json')).then(() => watch(folder.uri.fsPath)).catch(() => {});
    }
}
module.exports = {activate};
