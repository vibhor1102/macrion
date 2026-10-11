// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const vscode = require('vscode');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const {Bonjour} = require('bonjour-service');
const {request} = require('./client');
const {identity, startReceiver} = require('./receiver');
const {readProject, readCompletionResources, writeConnection, updateProjectTypings, contentHash, isMacroFile, UUID} = require('./project');
const {registerResourceCompletion} = require('./resource-completion');
const {openManagedProject, findProject, refreshProject} = require('./managed-projects');
const {MacroCatalog} = require('./catalog');

function activate(context) {
    const output = vscode.window.createOutputChannel('Macrion');
    const queues = new Map(), pending = new Set(), timers = new Map(), watchers = new Map();
    const opening = new Map(), pulling = new Set(), changes = new vscode.EventEmitter();
    let discovering, lastDiscovery = 0;
    const storedEndpoint = () => context.globalState.get('phone');
    const secretKey = pin => `macrion.phone.${pin}`;
    let receiver, disposed = false, online = false, checking = false, awaitingApproval = false;
    const catalog = new MacroCatalog(pin => call('GET', '/v1/macros', undefined, pin), () => changes.fire());
    const cached = context.globalState.get('catalog');
    try { catalog.setPhone(storedEndpoint()?.fingerprint, cached?.fingerprint === storedEndpoint()?.fingerprint ? cached.macros : []); }
    catch { catalog.setPhone(storedEndpoint()?.fingerprint); }
    const view = vscode.window.createTreeView('macrion.macros', {treeDataProvider: {
        onDidChangeTreeData: changes.event,
        getChildren: item => item ? [] : catalog.items,
        getTreeItem: macro => {
            const item = new vscode.TreeItem(macro.name, vscode.TreeItemCollapsibleState.None);
            item.id = `${macro.fingerprint}:${macro.id}`;
            item.iconPath = new vscode.ThemeIcon('file-code');
            item.tooltip = `${macro.name} · Phone revision ${macro.revision}`;
            item.command = {command: 'macrion.openMacro', title: 'Open macro', arguments: [macro]};
            return item;
        },
    }, showCollapseAll: false});
    let statusText = '';
    const setStatus = (text, detail = '') => {
        statusText = text;
        view.description = storedEndpoint()?.name || 'Phone';
        view.message = `${text}${detail ? ' · ' + detail : ''}`;
    };
    setStatus('Starting connection');
    void vscode.commands.executeCommand('setContext', 'macrion.paired', !!storedEndpoint());

    async function refreshCatalog() {
        if (disposed || !storedEndpoint()) return;
        const pin = storedEndpoint().fingerprint;
        try {
            const macros = await catalog.refresh();
            if (disposed || storedEndpoint()?.fingerprint !== pin) return;
            await context.globalState.update('catalog', {fingerprint: pin, macros});
            online = true;
            if (['Starting connection', 'Ready', 'Disconnected', 'Connected', 'Approval requested'].includes(statusText)) {
                setStatus('Connected', macros.length ? 'Select a macro to open it.' : 'No Advanced macros on this phone.');
            }
        } catch (error) {
            if (disposed || storedEndpoint()?.fingerprint !== pin) return;
            online = false;
            setStatus('Disconnected', error.status === 401 ? 'Pair again from your phone.' :
                'Enable Connect computer on your phone. Downloaded macros remain available offline.');
            output.appendLine(`Macro list: ${error.message}`);
        }
    }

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
            {label: 'Phone macros', command: 'macrion.open'},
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
    context.subscriptions.push(registerResourceCompletion(vscode, projectRoot, async root => {
        const saved = await readCompletionResources(root);
        const draft = vscode.workspace.textDocuments.find(document => document.uri.scheme === 'file' &&
            document.uri.fsPath === path.join(root, 'resources.json'));
        if (!draft) return saved;
        const text = draft.getText();
        if (Buffer.byteLength(text) > 2 * 1024 * 1024) return undefined;
        return JSON.parse(text);
    }));
    function dirty(root) {
        return vscode.workspace.textDocuments.some(document => document.isDirty &&
            document.uri.scheme === 'file' && isMacroFile(root, document.uri.fsPath));
    }
    function enqueue(root, action) {
        const previous = queues.get(root) || Promise.resolve();
        const operation = previous.catch(() => {}).then(action).finally(() => {
            if (queues.get(root) === operation) queues.delete(root);
        });
        queues.set(root, operation);
        return operation;
    }
    async function pullOpenProjects() {
        const endpoint = storedEndpoint();
        if (!online || !endpoint) return;
        for (const root of watchers.keys()) {
            await enqueue(root, async () => {
                const {config} = await readProject(root);
                if (config.fingerprint !== endpoint.fingerprint) return;
                const macro = catalog.items.find(item => item.id === config.id);
                if (!macro || macro.revision <= config.revision) return;
                const typings = await fs.readFile(path.join(context.extensionPath, 'typings/macrion/__init__.pyi'), 'utf8');
                pulling.add(root);
                try {
                    const result = await refreshProject({root, macro, endpoint, typings, dirty,
                        fetchDocument: id => call('GET', `/v1/macros/${id}`, undefined, endpoint.fingerprint)});
                    if (result.warning) setStatus('Changes on both devices', result.warning);
                    else if (result.updated) {
                        pending.delete(root);
                        setStatus('Synced', 'Phone changes downloaded. Applies on next Play.');
                    }
                } finally { pulling.delete(root); }
            }).catch(error => { output.appendLine(`Download: ${error.message}`); setStatus('Needs attention', error.message); });
        }
    }
    function sync(root, manual = false) {
        return enqueue(root, async () => {
            if (dirty(root)) { pending.add(root); setStatus('Unsaved changes', 'Save your local files before syncing.'); return; }
            const {config, payload} = await readProject(root);
            // A download may generate delayed filesystem events. Do not echo unchanged
            // content back to the phone or unnecessarily increment its revision.
            if (config.syncedHash === contentHash(payload)) { pending.delete(root); return; }
            setStatus('Syncing');
            const result = await call('PUT', `/v1/macros/${config.id}`, payload, config.fingerprint);
            if (!Number.isSafeInteger(result.revision) || result.revision <= config.revision) throw Error('Invalid phone revision.');
            await writeConnection(root, {...config, revision: result.revision, syncedHash: contentHash(payload)});
            pending.delete(root); setStatus('Synced', `Revision ${result.revision}. Applies on next Play.`);
            void refreshCatalog();
        }).catch(error => {
            const editorOpen = error.status === 409 && error.message === "Close this macro's phone editor before synchronizing";
            setStatus(editorOpen ? 'Waiting for phone editor' : error.status === 409 ? 'Conflict' : 'Pending', error.message);
            output.appendLine(`Sync: ${error.message}`);
            // A still-open phone editor is temporary; a revision conflict needs author action.
            if (editorOpen || (!error.status && /ECONN|EHOST|ENET|timed out|socket|offline/i.test(error.message))) pending.add(root);
            else pending.delete(root);
            if (manual) vscode.window.showErrorMessage(error.message);
        });
    }
    function schedule(root) {
        if (pulling.has(root) || !vscode.workspace.getConfiguration('macrion').get('syncOnSave', true)) return;
        clearTimeout(timers.get(root));
        timers.set(root, setTimeout(() => { timers.delete(root); void sync(root); }, 500));
    }
    function watch(root) {
        if (watchers.has(root)) return;
        const watcher = vscode.workspace.createFileSystemWatcher(new vscode.RelativePattern(root, '{program.py,resources.json,images/**}'));
        for (const event of ['onDidChange', 'onDidCreate', 'onDidDelete']) context.subscriptions.push(watcher[event](() => schedule(root)));
        watchers.set(root, watcher); context.subscriptions.push(watcher);
    }
    async function updateTypings(root) {
        await readProject(root); // Only upgrade a valid Macrion project, including offline.
        const typings = await fs.readFile(path.join(context.extensionPath, 'typings/macrion/__init__.pyi'), 'utf8');
        await updateProjectTypings(root, typings);
    }
    async function open() {
        await vscode.commands.executeCommand('workbench.view.extension.macrion');
        await refreshCatalog();
    }
    function openMacro(macro) {
        const endpoint = storedEndpoint();
        if (!endpoint || macro?.fingerprint !== endpoint.fingerprint || !UUID.test(macro.id)) {
            throw Error('Refresh the list for the connected phone before opening a macro.');
        }
        const key = `${macro.fingerprint}:${macro.id}`;
        if (opening.has(key)) return opening.get(key);
        const work = (async () => {
            let result;
            if (!online) {
                const root = await findProject(os.homedir(), macro.fingerprint, macro.id);
                if (!root) throw Error('Reconnect the phone to download this macro for the first time.');
                await enqueue(root, () => updateTypings(root));
                result = {root};
            } else {
                const typings = await fs.readFile(path.join(context.extensionPath, 'typings/macrion/__init__.pyi'), 'utf8');
                const root = await findProject(os.homedir(), macro.fingerprint, macro.id);
                const load = async () => {
                    if (root) pulling.add(root);
                    try {
                        return await openManagedProject({home: os.homedir(), macro, endpoint, typings, dirty,
                            fetchDocument: id => call('GET', `/v1/macros/${id}`, undefined, macro.fingerprint)});
                    } finally { if (root) pulling.delete(root); }
                };
                result = root ? await enqueue(root, load) : await load();
            }
            if (result.warning) await vscode.window.showWarningMessage(result.warning);
            const folders = vscode.workspace.workspaceFolders || [];
            if (folders.length === 1 && folders[0].uri.fsPath === result.root) {
                watch(result.root);
                await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(vscode.Uri.file(path.join(result.root, 'program.py'))));
            } else {
                // Opening a folder reloads the extension host. Persist the source to reveal
                // after activation rather than continuing work on the disposed old window.
                await context.globalState.update('openProject', result.root);
                await vscode.commands.executeCommand('vscode.openFolder', vscode.Uri.file(result.root), {forceReuseWindow: true});
            }
        })().finally(() => opening.delete(key));
        opening.set(key, work);
        return work;
    }
    function command(name, action) {
        context.subscriptions.push(vscode.commands.registerCommand(name, async (...args) => { try { await action(...args); } catch (error) { setStatus('Needs attention', error.message); vscode.window.showErrorMessage(error.message); } }));
    }
    command('macrion.connection', connectionMenu);
    command('macrion.open', open);
    command('macrion.openMacro', openMacro);
    command('macrion.refresh', async () => { await refreshCatalog(); await pullOpenProjects(); });
    command('macrion.sync', async () => sync(await currentRoot(), true));
    command('macrion.forget', async () => {
        const endpoint = storedEndpoint();
        if (endpoint) await context.secrets.delete(secretKey(endpoint.fingerprint));
        await context.globalState.update('phone', undefined); pending.clear(); online = false;
        catalog.setPhone(undefined);
        await context.globalState.update('catalog', undefined);
        await vscode.commands.executeCommand('setContext', 'macrion.paired', false);
        setStatus('Ready', 'On the phone: Connect computer → select this VS Code window.');
    });
    context.subscriptions.push(vscode.workspace.onDidSaveTextDocument(async document => {
        const root = await projectRoot(document.uri); if (root && isMacroFile(root, document.uri.fsPath)) { watch(root); schedule(root); }
    }));
    context.subscriptions.push(vscode.workspace.onDidChangeTextDocument(async event => {
        const root = await projectRoot(event.document.uri); if (root && !pulling.has(root) && event.document.isDirty && isMacroFile(root, event.document.uri.fsPath)) setStatus('Unsaved changes');
    }));
    const retry = setInterval(() => { for (const root of pending) if (!queues.has(root) && vscode.workspace.getConfiguration('macrion').get('syncOnSave', true)) void sync(root); }, 10000);
    const heartbeat = setInterval(async () => {
        if (checking || disposed || awaitingApproval || !storedEndpoint()) return;
        checking = true;
        try {
            await refreshCatalog();
            if (online) await pullOpenProjects();
        } catch (error) { online = false; setStatus('Disconnected', `${error.message} Saved files stay on this computer.`); }
        finally { checking = false; }
    }, 15000);
    context.subscriptions.push(view, changes, output,
        view.onDidChangeVisibility(event => { if (event.visible) void refreshCatalog(); }),
        {dispose: () => { disposed = true; receiver?.dispose(); clearInterval(heartbeat); clearInterval(retry); for (const timer of timers.values()) clearTimeout(timer); }});
    // Startup activation makes the computer discoverable without clicking a control.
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
            if (statusText === 'Approval requested') setStatus(online ? 'Connected' : 'Ready',
                online ? storedEndpoint()?.name : 'On the phone: Connect computer → select this VS Code window.');
        },
        connected: async (endpoint, token) => {
            if (disposed) return;
            await context.secrets.store(secretKey(endpoint.fingerprint), token);
            await context.globalState.update('phone', endpoint);
            catalog.setPhone(endpoint.fingerprint);
            await vscode.commands.executeCommand('setContext', 'macrion.paired', true);
            online = true; setStatus('Connected', endpoint.name);
            // Selecting/approving a phone only retrieves its catalog. The author chooses
            // which macro to download; UI failures must not fail the pairing handshake.
            setTimeout(() => {
                if (disposed) return;
                void open().catch(error => output.appendLine(`Sidebar: ${error.message}`));
                void vscode.window.showInformationMessage('Phone connected. Select a macro in the Macrion sidebar to start editing.');
            }, 0);
        },
        onError: error => output.appendLine(`Connection: ${error.message}`),
    })).then(value => {
        receiver = value;
        if (disposed) value.dispose();
        else {
            if (!online) setStatus('Ready', storedEndpoint() ? 'Reconnecting to your phone…' : 'On the phone: Connect computer → select this VS Code window.');
            output.appendLine(`Discoverable on the local network as VS Code · ${os.hostname()} (port ${value.port}).`);
        }
    }).catch(error => { if (!disposed) { setStatus('Unavailable', error.message); output.appendLine(`Discovery: ${error.message}`); } });
    for (const folder of vscode.workspace.workspaceFolders || []) if (folder.uri.scheme === 'file') {
        void fs.stat(path.join(folder.uri.fsPath, '.macrion/connection.json')).then(async () => {
            watch(folder.uri.fsPath);
            await enqueue(folder.uri.fsPath, () => updateTypings(folder.uri.fsPath));
        }).catch(error => {
            if (error.code !== 'ENOENT') output.appendLine(`Type definitions: ${error.message}`);
        });
        if (context.globalState.get('openProject') === folder.uri.fsPath) {
            void context.globalState.update('openProject', undefined).then(async () => {
                await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(vscode.Uri.file(path.join(folder.uri.fsPath, 'program.py'))));
            }).catch(error => output.appendLine(`Open macro: ${error.message}`));
        }
    }
    void refreshCatalog();
}
module.exports = {activate};
