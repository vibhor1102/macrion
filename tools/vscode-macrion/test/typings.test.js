// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const {execFile} = require('node:child_process');
const {promisify} = require('node:util');
const {createProject} = require('../src/project');

test('Pyright recognizes implicit macro, validates calls and preserves standard Python builtins', async t => {
    const parent = await fs.mkdtemp(path.join(os.tmpdir(), 'macrion-typings-'));
    t.after(() => fs.rm(parent, {recursive: true, force: true}));
    const sdk = await fs.readFile(path.join(__dirname, '../typings/macrion/__init__.pyi'), 'utf8');
    const root = await createProject(parent, {
        protocol: 1, id: '00000000-0000-4000-8000-000000000000', revision: 1,
        source: 'macro.sleep(float(len([1, 2])) / 10)\nmacro.tap(100, 200)\nmacro.gesture("reward")\nmacro.detect_image("ready", region={"left": 0, "top": 0, "right": 100, "bottom": 100})\n',
        resources: {name: 'Typing check', imageTargets: []}, images: {},
    }, {fingerprint: '1'.repeat(64)}, sdk);
    await fs.writeFile(path.join(root, 'explicit.py'), 'from macrion import macro\nmacro.detect_number("coins")\n');
    async function analyze() {
        const command = require.resolve('pyright/index.js');
        try {
            const result = await promisify(execFile)(process.execPath, [command, '--outputjson'], {cwd: root, timeout: 30000});
            return JSON.parse(result.stdout);
        } catch (error) {
            if (error.code !== 1 || !error.stdout) throw error;
            return JSON.parse(error.stdout);
        }
    }
    const valid = await analyze();
    assert.equal(valid.summary.errorCount, 0, JSON.stringify(valid.generalDiagnostics));
    await fs.writeFile(path.join(root, 'program.py'), 'macro.sleep("slow")\nmacro.not_a_real_action()\nmacro.detect_image("ready", region=[0, 0, 100, 100])\n');
    const invalid = await analyze();
    assert.ok(invalid.generalDiagnostics.some(item => item.rule === 'reportArgumentType'));
    assert.ok(invalid.generalDiagnostics.some(item => item.rule === 'reportAttributeAccessIssue'));
    assert.ok(!invalid.generalDiagnostics.some(item => item.rule === 'reportUndefinedVariable'));
    assert.ok(invalid.generalDiagnostics.some(item => item.rule === 'reportArgumentType' && item.range.start.line === 2));
});
