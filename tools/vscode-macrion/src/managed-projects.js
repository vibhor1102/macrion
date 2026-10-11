// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const fs = require('node:fs/promises');
const path = require('node:path');
const {createProject, readProject, writeConnection, updateProjectTypings, validateConnection, contentHash, imageIds, UUID} = require('./project');

function phoneDirectory(home, fingerprint) {
    if (!/^[a-f0-9]{64}$/.test(fingerprint)) throw Error('Invalid phone identity.');
    return path.join(home, '.Macrion', fingerprint);
}
async function findProject(home, fingerprint, id) {
    if (!UUID.test(id)) throw Error('Invalid macro identity.');
    const parent = phoneDirectory(home, fingerprint);
    let entries;
    try { entries = await fs.readdir(parent, {withFileTypes: true}); }
    catch (error) { if (error.code === 'ENOENT') return; throw error; }
    for (const entry of entries) {
        if (!entry.isDirectory() || entry.name.startsWith('.')) continue;
        const root = path.join(parent, entry.name);
        try {
            const marker = path.join(root, '.macrion/connection.json');
            const real = await fs.realpath(marker);
            if (!real.startsWith((await fs.realpath(root)) + path.sep)) continue;
            const config = validateConnection(JSON.parse(await fs.readFile(real, 'utf8')));
            if (config.id === id && config.fingerprint === fingerprint) return root;
        } catch { /* Other folders, including user-managed Git work, are not projects. */ }
    }
}

/** Replace only transferred content; never touch Git, IDE settings, or extra user files. */
async function refreshContent(root, document, endpoint, typings, expected, dirty) {
    const staging = await fs.mkdtemp(path.join(path.dirname(root), '.download-'));
    const moved = [];
    try {
        const fresh = await createProject(staging, document, endpoint, typings);
        const {config} = await readProject(fresh); // Validate all content before changing the existing folder.
        const previous = await readProject(root);
        const ownedImages = new Set(imageIds(previous.payload.resources).map(id => `${id}.bin`));
        // Keep unreferenced user files in images/ too. Only declared image assets are transferred.
        for (const name of await fs.readdir(path.join(root, 'images'))) {
            if (ownedImages.has(name)) continue;
            const destination = path.join(fresh, 'images', name);
            try { await fs.lstat(destination); throw Error(`Downloaded image would replace an unrelated local file: ${name}.`); }
            catch (error) { if (error.code !== 'ENOENT') throw error; }
            await fs.cp(path.join(root, 'images', name), destination, {recursive: true, dereference: false});
        }
        const latest = await readProject(root);
        if (dirty(root) || latest.config.revision !== expected.config.revision || contentHash(latest.payload) !== expected.config.syncedHash) {
            throw Error('Local files changed while preparing the download. They were kept unchanged.');
        }
        for (const name of ['program.py', 'resources.json', 'images']) {
            const target = path.join(root, name), backup = path.join(staging, `old-${name}`);
            await fs.rename(target, backup);
            const move = {target, backup}; moved.push(move);
            await fs.rename(path.join(fresh, name), target);
        }
        await writeConnection(root, config);
    } catch (error) {
        for (const {target, backup} of moved.reverse()) {
            await fs.rm(target, {recursive: true, force: true});
            await fs.rename(backup, target);
        }
        throw error;
    } finally { await fs.rm(staging, {recursive: true, force: true}); }
}

async function openManagedProject({home, macro, endpoint, fetchDocument, typings, dirty = () => false}) {
    const parent = phoneDirectory(home, endpoint.fingerprint);
    let root = await findProject(home, endpoint.fingerprint, macro.id);
    if (!root) {
        const document = await fetchDocument(macro.id);
        if (document.id !== macro.id) throw Error('Phone returned a different macro.');
        await fs.mkdir(parent, {recursive: true, mode: 0o700});
        root = await createProject(parent, document, endpoint, typings);
        return {root};
    }
    return refreshProject({root, macro, endpoint, fetchDocument, typings, dirty});
}

/** Shared by a sidebar selection and polling an already-open workspace. */
async function refreshProject({root, macro, endpoint, fetchDocument, typings, dirty = () => false}) {
    // A newer phone revision may be pulled only when saved local content still
    // matches its last successful download/upload and there are no editor drafts.
    let local;
    try { local = await readProject(root); }
    catch { return {root, warning: 'Local files need attention. They were kept unchanged.'}; }
    if (local.config.id !== macro.id || local.config.fingerprint !== endpoint.fingerprint) throw Error('Macro identity changed.');
    // Refresh SDK metadata even without a phone change or with local drafts.
    // It is independent of the transferred content and never triggers a sync.
    await updateProjectTypings(root, typings);
    if (macro.revision <= local.config.revision) return {root};
    if (dirty(root) || !local.config.syncedHash || contentHash(local.payload) !== local.config.syncedHash) {
        return {root, warning: 'The phone has a newer version and this folder has local changes. Both were kept; compare the versions before syncing.'};
    }
    const document = await fetchDocument(macro.id);
    if (document.id !== macro.id || document.revision < macro.revision) throw Error('Phone returned a different or older macro.');
    // Recheck after the network wait; another editor or a Git checkout may have changed files.
    const current = await readProject(root);
    if (dirty(root) || current.config.revision !== local.config.revision || contentHash(current.payload) !== local.config.syncedHash) {
        return {root, warning: 'Local files changed while downloading. They were kept unchanged.'};
    }
    await refreshContent(root, document, endpoint, typings, local, dirty);
    return {root, updated: true};
}
module.exports = {phoneDirectory, findProject, openManagedProject, refreshProject};
