// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const fs = require('node:fs/promises');
const path = require('node:path');
const {createHash, randomUUID} = require('node:crypto');
const {MAX_BYTES} = require('./client');
const KEY = /^[A-Za-z0-9_-]{1,64}$/;
function utf8(bytes) { return new TextDecoder('utf-8', {fatal: true, ignoreBOM: true}).decode(bytes); }
const UUID = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/;
function contentHash(document) {
    function canonical(value) {
        if (Array.isArray(value)) return value.map(canonical);
        if (value && typeof value === 'object') return Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])]));
        return value;
    }
    return createHash('sha256').update(JSON.stringify(canonical({source: document.source, resources: document.resources, images: document.images}))).digest('hex');
}
function imageIds(resources) {
    if (!resources || !Array.isArray(resources.imageTargets) || resources.imageTargets.length > 64) throw Error('Invalid image target list.');
    const ids = resources.imageTargets.map(target => target.id);
    if (ids.some(id => typeof id !== 'string' || !KEY.test(id)) || new Set(ids).size !== ids.length) throw Error('Invalid or duplicate image resource ID.');
    return ids;
}
function validateConnection(config) {
    if (!UUID.test(config.id) || !Number.isSafeInteger(config.revision) || config.revision < 1 || !/^[a-f0-9]{64}$/.test(config.fingerprint)) throw Error('Invalid project connection file.');
    return config;
}
function isMacroFile(root, file) {
    const relative = path.relative(root, file);
    return relative === 'program.py' || relative === 'resources.json' ||
        relative.startsWith('images' + path.sep);
}
async function insideFile(root, relative, max) {
    const name = path.join(root, relative);
    const realRoot = await fs.realpath(root), realName = await fs.realpath(name);
    if (!realName.startsWith(realRoot + path.sep)) throw Error('Project files must stay inside this macro folder.');
    const stat = await fs.stat(realName);
    if (!stat.isFile() || stat.size > max) throw Error(`Invalid or oversized ${relative}.`);
    return fs.readFile(realName);
}
async function readProject(root) {
    const config = validateConnection(JSON.parse(utf8(await insideFile(root, '.macrion/connection.json', 4096))));
    const source = utf8(await insideFile(root, 'program.py', 512 * 1024));
    const resources = JSON.parse(utf8(await insideFile(root, 'resources.json', 2 * 1024 * 1024)));
    const images = Object.create(null);
    for (const id of imageIds(resources)) images[id] = (await insideFile(root, `images/${id}.bin`, 4 * 1024 * 1024)).toString('base64');
    const payload = {protocol: 1, id: config.id, revision: config.revision, source, resources, images};
    if (Buffer.byteLength(JSON.stringify(payload)) > MAX_BYTES) throw Error('Macro exceeds the transfer size limit.');
    return {config, payload};
}
async function readCompletionResources(root) {
    validateConnection(JSON.parse(utf8(await insideFile(root, '.macrion/connection.json', 4096))));
    return JSON.parse(utf8(await insideFile(root, 'resources.json', 2 * 1024 * 1024)));
}
async function writeConnection(root, config) {
    const target = path.join(root, '.macrion/connection.json');
    const temp = target + '.tmp';
    await fs.writeFile(temp, JSON.stringify(config, null, 2) + '\n', {mode: 0o600});
    await fs.rename(temp, target);
}
/** Editor metadata is extension-owned and does not change macro content/revision. */
async function updateProjectTypings(root, typings) {
    const realRoot = await fs.realpath(root);
    const directory = path.join(root, '.macrion/typings');
    // Validate each parent before creating children or writing any files. A user
    // symlink must not redirect generated metadata outside the managed folder.
    for (const relative of ['.macrion', '.macrion/typings', '.macrion/typings/macrion']) {
        const parent = path.join(root, relative);
        try { await fs.mkdir(parent); } catch (error) { if (error.code !== 'EEXIST') throw error; }
        if (!(await fs.realpath(parent)).startsWith(realRoot + path.sep)) throw Error('Type definitions must stay inside this macro folder.');
    }
    const builtins = await fs.readFile(path.join(__dirname, '../typings/__builtins__.pyi'), 'utf8');
    for (const [relative, content] of [['macrion/__init__.pyi', typings], ['__builtins__.pyi', builtins]]) {
        const target = path.join(directory, relative);
        try {
            const stat = await fs.lstat(target);
            if (!stat.isFile() || stat.isSymbolicLink()) throw Error('Type definitions must be regular files.');
            if (await fs.readFile(target, 'utf8') === content) continue;
        } catch (error) { if (error.code !== 'ENOENT') throw error; }
        const temp = target + '.' + randomUUID() + '.tmp';
        try {
            await fs.writeFile(temp, content, {flag: 'wx'});
            await fs.rename(temp, target);
        } finally { await fs.rm(temp, {force: true}); }
    }
}
async function createProject(parent, document, endpoint, typings) {
    if (document.protocol !== 1) throw Error('Unsupported macro document.');
    const config = validateConnection({id: document.id, revision: document.revision, fingerprint: endpoint.fingerprint, syncedHash: contentHash(document)});
    const ids = imageIds(document.resources);
    if (typeof document.source !== 'string' || !document.images || Object.keys(document.images).sort().join() !== [...ids].sort().join()) throw Error('Invalid macro document.');
    const stem = (document.resources.name || 'Macro').replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 48) || 'Macro';
    // mkdir without recursive creates an independent folder and never overwrites existing work.
    let root;
    for (let number = 0; ; number++) {
        root = path.join(parent, `${stem}-${document.id.slice(0, 8)}${number ? '-' + number : ''}`);
        try { await fs.mkdir(root); break; } catch (error) { if (error.code !== 'EEXIST') throw error; }
    }
    try {
        await fs.mkdir(path.join(root, 'images'));
        await fs.writeFile(path.join(root, 'program.py'), document.source);
        await fs.writeFile(path.join(root, 'resources.json'), JSON.stringify(document.resources, null, 2) + '\n');
        for (const id of ids) {
            if (typeof document.images[id] !== 'string') throw Error('Invalid image data.');
            const bytes = Buffer.from(document.images[id], 'base64');
            if (bytes.length > 4 * 1024 * 1024) throw Error('Image resource is too large.');
            await fs.writeFile(path.join(root, `images/${id}.bin`), bytes);
        }
        await updateProjectTypings(root, typings);
        await fs.writeFile(path.join(root, 'pyrightconfig.json'), JSON.stringify({stubPath: '.macrion/typings', pythonVersion: '3.14'}, null, 2) + '\n');
        await fs.writeFile(path.join(root, '.gitignore'), '.macrion/connection.json\n.macrion/connection.json.tmp\n__pycache__/\n');
        await fs.mkdir(path.join(root, '.vscode'));
        await fs.writeFile(path.join(root, '.vscode/settings.json'), JSON.stringify({
            'files.exclude': {'.macrion': true, 'pyrightconfig.json': true},
        }, null, 2) + '\n');
        await writeConnection(root, config);
        return root;
    } catch (error) { await fs.rm(root, {recursive: true, force: true}); throw error; }
}
module.exports = {imageIds, readProject, readCompletionResources, createProject, writeConnection, updateProjectTypings, validateConnection, contentHash, isMacroFile, UUID};
