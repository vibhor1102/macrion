// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {MacroCatalog, decodeCatalog} = require('../src/catalog');
const macro = {id: '00000000-0000-4000-8000-000000000000', name: 'Test', revision: 1};
test('catalog fetch is coalesced and only returns macro summaries', async () => {
    let calls = 0;
    const catalog = new MacroCatalog(async pin => { calls++; assert.equal(pin, 'phone'); return {protocol: 1, macros: [macro]}; });
    catalog.setPhone('phone');
    const first = catalog.refresh(), second = catalog.refresh();
    assert.equal(first, second);
    assert.deepEqual(await first, [{...macro, fingerprint: 'phone'}]);
    assert.equal(calls, 1);
});
test('reply from previous phone cannot replace new phone catalog', async () => {
    let resolve;
    const catalog = new MacroCatalog(() => new Promise(done => { resolve = done; }));
    catalog.setPhone('old');
    const loading = catalog.refresh();
    await Promise.resolve();
    catalog.setPhone('new', [{...macro, name: 'New phone'}]);
    resolve({protocol: 1, macros: [macro]});
    await loading;
    assert.equal(catalog.items[0].name, 'New phone');
    assert.equal(catalog.items[0].fingerprint, 'new');
});
test('ambiguous or invalid catalog identities are rejected', () => {
    assert.throws(() => decodeCatalog({protocol: 1, macros: [macro, macro]}, 'phone'));
    assert.throws(() => decodeCatalog({protocol: 1, macros: [{...macro, revision: 0}]}, 'phone'));
});
