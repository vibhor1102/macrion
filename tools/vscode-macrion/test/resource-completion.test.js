// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {resourceContext, resourceSuggestions, registerResourceCompletion} = require('../src/resource-completion');
const fixtures = require('./fixtures/resource-context.json');

test('desktop and phone share literal context, replacement and exclusion fixtures', () => {
    for (const fixture of fixtures) {
        const offset = fixture.source.indexOf('<cursor>'), source = fixture.source.replace('<cursor>', '');
        const context = resourceContext(source, offset);
        if (!fixture.kind) assert.equal(context, undefined, fixture.source);
        else {
            assert.equal(context?.kind.collection, fixture.kind, fixture.source);
            assert.equal(context.prefix, fixture.prefix, fixture.source);
            assert.equal(source.slice(context.start, context.end), fixture.replacement, fixture.source);
        }
    }
});
test('suggestions use only the requested kind, match friendly names or keys, and insert stable references', () => {
    const resources = {imageTargets: [{id: 'image_123', name: 'Start battle'}, {id: 'reward', name: 'Reward'},
        {id: 'bad\'quote', name: 'Start bad'}], gestures: [{id: 'swipe', name: 'Start swipe'}],
        settings: [{key: 'collect', name: 'Collect rewards'}]};
    const context = resourceContext("macro.detect_image('STA", 23);
    assert.deepEqual(resourceSuggestions(resources, context).map(item => [item.name, item.text]), [['Start battle', "image_123'"]]);
    context.prefix = 'image_';
    assert.equal(resourceSuggestions(resources, context)[0].key, 'image_123');
    const setting = resourceContext('macro.setting("col', 18);
    assert.deepEqual(resourceSuggestions(resources, setting).map(item => item.text), ['collect"']);
    assert.deepEqual(resourceSuggestions({imageTargets: 'bad'}, context), []);
});
test('VS Code provider scopes completion to managed Python files and honors cancellation', async () => {
    let provider, contextRoot, reads = 0;
    const vscode = {CompletionItem: class {constructor(label, kind) {this.label = label; this.kind = kind;}},
        CompletionItemKind: {Value: 12}, Range: class {constructor(start, end) {this.start = start; this.end = end;}},
        languages: {registerCompletionItemProvider(selector, value, ...triggers) {
            assert.deepEqual(selector, {language: 'python', scheme: 'file'});
            assert.deepEqual(triggers, ['"', "'"]); provider = value; return {};
        }}};
    registerResourceCompletion(vscode, async () => contextRoot, async () => { reads++; return {gestures: [{id: 'g1', name: 'Swipe away'}]}; });
    const source = "macro.gesture('Swi')";
    const document = {uri: {}, getText: () => source, offsetAt: position => position.character,
        positionAt: offset => ({line: 0, character: offset})};
    const position = {character: source.indexOf("')")}, token = {isCancellationRequested: false};
    assert.equal(await provider.provideCompletionItems(document, position, token), undefined);
    assert.equal(reads, 0);
    contextRoot = '/macro';
    const [item] = await provider.provideCompletionItems(document, position, token);
    assert.deepEqual(item.label, {label: 'Swipe away', description: 'g1'});
    assert.equal(item.insertText, "g1'");
    assert.equal(source.slice(item.range.start.character, item.range.end.character), "Swi'");
    assert.match(item.documentation, /stable key/);
    token.isCancellationRequested = true;
    assert.equal(await provider.provideCompletionItems(document, position, token), undefined);
    assert.equal(reads, 1);
});
test('edits during asynchronous metadata reads discard completion for the old document', async () => {
    let provider;
    const document = {version: 1, uri: {}, getText: () => "macro.setting('", offsetAt: () => 15};
    const vscode = {languages: {registerCompletionItemProvider(_selector, value) {provider = value; return {};}}};
    registerResourceCompletion(vscode, async () => '/macro', async () => {
        document.version++;
        return {settings: [{key: 'collect', name: 'Collect rewards'}]};
    });
    assert.equal(await provider.provideCompletionItems(document, {}, {isCancellationRequested: false}), undefined);
});
