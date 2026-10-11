// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const {imageIds, createProject, readProject, readCompletionResources, writeConnection, updateProjectTypings} = require('../src/project');
const endpoint = {fingerprint: '1'.repeat(64)};
const document = {protocol: 1, id: '00000000-0000-4000-8000-000000000000', revision: 1, source: '# café 🌿\r\nfrom macrion import macro\r\n', resources: {name: 'Test', imageTargets: [{id: 'ready'}], gestures: [{id: 'reward', name: 'Reward', strokes: []}]}, images: {ready: Buffer.from([1, 2, 3]).toString('base64')}};
async function temp(t) { const root = await fs.mkdtemp(path.join(os.tmpdir(), 'macrion-extension-')); t.after(() => fs.rm(root, {force: true, recursive: true})); return root; }
test('desktop roundtrip preserves exact Unicode source and original image bytes', async t => {
    const root = await createProject(await temp(t), document, endpoint, '# SDK');
    const result = await readProject(root);
    assert.deepEqual(JSON.parse(JSON.stringify(result.payload)), document);
    assert.equal(result.config.fingerprint, endpoint.fingerprint);
    assert.equal(await fs.readFile(path.join(root, '.macrion/typings/macrion/__init__.pyi'), 'utf8'), '# SDK');
    assert.equal(await fs.readFile(path.join(root, '.macrion/typings/__builtins__.pyi'), 'utf8'),
        await fs.readFile(path.join(__dirname, '../typings/__builtins__.pyi'), 'utf8'));
});
test('metadata upgrade preserves authored content and repeated upgrades do not rewrite files', async t => {
    const root = await createProject(await temp(t), document, endpoint, '# old SDK');
    const before = await readProject(root);
    await fs.unlink(path.join(root, '.macrion/typings/__builtins__.pyi')); // Older downloaded project.
    await updateProjectTypings(root, '# new SDK');
    const stub = path.join(root, '.macrion/typings/__builtins__.pyi');
    const sdk = path.join(root, '.macrion/typings/macrion/__init__.pyi');
    const timestamps = [(await fs.stat(stub)).mtimeMs, (await fs.stat(sdk)).mtimeMs];
    await updateProjectTypings(root, '# new SDK');
    assert.deepEqual([(await fs.stat(stub)).mtimeMs, (await fs.stat(sdk)).mtimeMs], timestamps);
    assert.equal(await fs.readFile(sdk, 'utf8'), '# new SDK');
    assert.deepEqual(await readProject(root), before);
});
test('metadata upgrades cannot follow a typings symlink outside the macro', async t => {
    const parent = await temp(t);
    const root = await createProject(parent, document, endpoint, '# SDK');
    const outside = path.join(parent, 'outside'); await fs.mkdir(outside);
    await fs.rm(path.join(root, '.macrion/typings'), {recursive: true});
    await fs.symlink(outside, path.join(root, '.macrion/typings'));
    await assert.rejects(updateProjectTypings(root, '# changed'), /inside this macro/);
    assert.deepEqual(await fs.readdir(outside), []);
});
test('repeated download creates independent folders and never replaces local edits', async t => {
    const parent = await temp(t);
    const first = await createProject(parent, document, endpoint, '');
    await fs.writeFile(path.join(first, 'program.py'), 'local work');
    const second = await createProject(parent, document, endpoint, '');
    assert.notEqual(first, second);
    assert.equal(await fs.readFile(path.join(first, 'program.py'), 'utf8'), 'local work');
});
test('resource IDs cannot escape images directory', () => {
    for (const id of ['../private', '/private', 'a/b', '']) assert.throws(() => imageIds({imageTargets: [{id}]}));
    assert.throws(() => imageIds({imageTargets: [{id: 'same'}, {id: 'same'}]}));
});
test('symlinked resource cannot read files outside macro ownership', async t => {
    const parent = await temp(t);
    const root = await createProject(parent, document, endpoint, '');
    const outside = path.join(parent, 'private'); await fs.writeFile(outside, 'not a resource');
    await fs.unlink(path.join(root, 'images/ready.bin')); await fs.symlink(outside, path.join(root, 'images/ready.bin'));
    await assert.rejects(readProject(root), /inside this macro/);
});
test('completion reads owned metadata without loading image files and rejects redirected resources', async t => {
    const parent = await temp(t);
    const root = await createProject(parent, document, endpoint, '');
    await fs.unlink(path.join(root, 'images/ready.bin'));
    assert.deepEqual(await readCompletionResources(root), document.resources);
    const outside = path.join(parent, 'private.json');
    await fs.writeFile(outside, JSON.stringify(document.resources));
    await fs.unlink(path.join(root, 'resources.json'));
    await fs.symlink(outside, path.join(root, 'resources.json'));
    await assert.rejects(readCompletionResources(root), /inside this macro/);
});
test('revision update changes connection state without modifying source', async t => {
    const root = await createProject(await temp(t), document, endpoint, '');
    const result = await readProject(root);
    await writeConnection(root, {...result.config, revision: 2});
    const updated = await readProject(root);
    assert.equal(updated.payload.revision, 2);
    assert.equal(updated.payload.source, document.source);
});

test('malformed UTF-8 source is refused without silently replacing authored characters', async t => {
    const root = await createProject(await temp(t), document, endpoint, '');
    await fs.writeFile(path.join(root, 'program.py'), Buffer.from([0xff, 0xfe]));
    await assert.rejects(readProject(root), /encoded data was not valid/);
    assert.deepEqual(await fs.readFile(path.join(root, 'program.py')), Buffer.from([0xff, 0xfe]));
});
test('pretty resource files can exceed compact metadata size without losing geometry', async t => {
    const root = await createProject(await temp(t), document, endpoint, '');
    const resources = {...document.resources, gestures: Array.from({length: 80}, (_, index) => ({id: `gesture_${index}`, name: 'Gesture', strokes: Array.from({length: 10}, () => ({path: {nodes: Array.from({length: 5}, () => ({position: {x: 10, y: 20}}))}, duration: 0.08, start: 0}))}))};
    const pretty = JSON.stringify(resources, null, 2);
    assert.ok(Buffer.byteLength(pretty) > 512000);
    await fs.writeFile(path.join(root, 'resources.json'), pretty);
    assert.deepEqual((await readProject(root)).payload.resources, resources);
});

test('valid resource keys matching JavaScript object properties retain their bytes', async t => {
    const special = JSON.parse(JSON.stringify(document));
    special.resources.imageTargets = [{id: '__proto__'}];
    special.images = JSON.parse('{"__proto__":"AQID"}');
    const root = await createProject(await temp(t), special, endpoint, '');
    assert.deepEqual(JSON.parse(JSON.stringify((await readProject(root)).payload)), special);
});
