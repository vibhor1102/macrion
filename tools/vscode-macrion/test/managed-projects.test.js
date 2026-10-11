// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const {openManagedProject, refreshProject, findProject, phoneDirectory} = require('../src/managed-projects');
const {readProject, contentHash, isMacroFile} = require('../src/project');
const endpoint = {fingerprint: '1'.repeat(64)};
const document = {protocol: 1, id: '00000000-0000-4000-8000-000000000000', revision: 1, source: 'print("first")\n', resources: {name: 'Test', imageTargets: [{id: 'ready'}]}, images: {ready: 'AQID'}};
async function setup(t) {
    const home = await fs.mkdtemp(path.join(os.tmpdir(), 'macrion-managed-'));
    t.after(() => fs.rm(home, {recursive: true, force: true}));
    let remote = structuredClone(document), downloads = 0;
    const args = {home, endpoint, typings: '# SDK', macro: {id: document.id, revision: 1}, fetchDocument: async () => { downloads++; return remote; }};
    const {root} = await openManagedProject(args);
    return {home, root, args, get downloads() { return downloads; }, update(value) { remote = {...value, revision: 2}; args.macro = {id: document.id, revision: 2}; }};
}
test('selection uses managed home folder and reopening or renaming does not duplicate/download', async t => {
    const state = await setup(t);
    assert.equal(path.dirname(state.root), phoneDirectory(state.home, endpoint.fingerprint));
    assert.equal((await openManagedProject(state.args)).root, state.root);
    assert.equal(state.downloads, 1);
    const renamed = path.join(path.dirname(state.root), 'My automation');
    await fs.rename(state.root, renamed);
    assert.equal(await findProject(state.home, endpoint.fingerprint, document.id), renamed);
    assert.equal((await openManagedProject(state.args)).root, renamed);
    assert.equal(state.downloads, 1);
    assert.equal(await findProject(state.home, '2'.repeat(64), document.id), undefined);
});
test('same-revision reopening upgrades old SDK metadata without downloading or touching a local draft', async t => {
    const state = await setup(t);
    await fs.unlink(path.join(state.root, '.macrion/typings/__builtins__.pyi'));
    await fs.writeFile(path.join(state.root, 'program.py'), 'macro.sleep(1)\n');
    const before = await readProject(state.root);
    const result = await openManagedProject({...state.args, typings: '# updated SDK', dirty: () => true});
    assert.equal(result.root, state.root);
    assert.equal(state.downloads, 1);
    assert.deepEqual(await readProject(state.root), before);
    assert.equal(await fs.readFile(path.join(state.root, '.macrion/typings/macrion/__init__.pyi'), 'utf8'), '# updated SDK');
    assert.match(await fs.readFile(path.join(state.root, '.macrion/typings/__builtins__.pyi'), 'utf8'), /macro: _MacrionMacro/);
});
test('new phone version updates owned files while preserving Git, IDE settings and extra image files', async t => {
    const state = await setup(t);
    const preserved = {'.git/config': '[user]\nname = Local\n', '.gitignore': 'my ignores', '.vscode/settings.json': '{"editor.fontSize":18}', 'notes.txt': 'personal notes', 'images/reference.txt': 'not transferred'};
    for (const [name, value] of Object.entries(preserved)) {
        await fs.mkdir(path.dirname(path.join(state.root, name)), {recursive: true});
        await fs.writeFile(path.join(state.root, name), value);
    }
    state.update({...document, source: 'print("phone")\n', resources: {...document.resources, imageTargets: [{id: 'new'}]}, images: {new: 'BAUG'}});
    const result = await refreshProject({...state.args, root: state.root});
    assert.equal(result.updated, true);
    const local = await readProject(state.root);
    assert.equal(local.payload.source, 'print("phone")\n');
    assert.equal(local.config.revision, 2);
    assert.equal(local.config.syncedHash, contentHash(local.payload));
    await assert.rejects(fs.stat(path.join(state.root, 'images/ready.bin')), {code: 'ENOENT'});
    for (const [name, value] of Object.entries(preserved)) assert.equal(await fs.readFile(path.join(state.root, name), 'utf8'), value);
});
test('saved local changes and unsaved editor drafts block phone replacement', async t => {
    const state = await setup(t);
    state.update({...document, source: '# phone'});
    assert.match((await refreshProject({...state.args, root: state.root, dirty: () => true})).warning, /local changes/);
    assert.equal(state.downloads, 1);
    await fs.writeFile(path.join(state.root, 'program.py'), '# local');
    assert.match((await openManagedProject(state.args)).warning, /local changes/);
    assert.equal(state.downloads, 1);
    assert.equal((await readProject(state.root)).payload.source, '# local');
});
test('local edit during download is kept and download is not applied', async t => {
    const state = await setup(t);
    state.update({...document, source: '# remote'});
    const result = await refreshProject({...state.args, root: state.root, fetchDocument: async () => {
        await fs.writeFile(path.join(state.root, 'program.py'), '# changed during fetch');
        return {...document, source: '# remote', revision: 2};
    }});
    assert.match(result.warning, /changed while downloading/);
    assert.equal((await readProject(state.root)).payload.source, '# changed during fetch');
    assert.equal((await readProject(state.root)).config.revision, 1);
});
test('invalid remote content leaves existing files intact and removes staging', async t => {
    const state = await setup(t);
    state.update({...document, images: {}});
    await assert.rejects(refreshProject({...state.args, root: state.root}), /Invalid macro document/);
    assert.equal((await readProject(state.root)).payload.source, document.source);
    assert.equal((await fs.readdir(path.dirname(state.root))).length, 1);
});
test('canonical content comparison ignores JSON key order and revision while tracking image bytes', () => {
    assert.equal(contentHash(document), contentHash({...document, revision: 42, resources: {imageTargets: [{id: 'ready'}], name: 'Test'}}));
    assert.notEqual(contentHash(document), contentHash({...document, images: {ready: 'BAUG'}}));
    assert.equal(isMacroFile('/macro', '/macro/.git/config'), false);
    assert.equal(isMacroFile('/macro', '/macro/README.md'), false);
    assert.equal(isMacroFile('/macro', '/macro/program.py'), true);
    assert.equal(isMacroFile('/macro', '/elsewhere/program.py'), false);
});
