// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const {UUID} = require('./project');
function decodeCatalog(value, fingerprint) {
    if (value?.protocol !== 1 || !Array.isArray(value.macros)) throw Error('Invalid phone macro list.');
    const ids = new Set();
    return value.macros.map(macro => {
        if (!UUID.test(macro.id) || ids.has(macro.id) || typeof macro.name !== 'string' ||
            !Number.isSafeInteger(macro.revision) || macro.revision < 1) throw Error('Invalid phone macro list.');
        ids.add(macro.id);
        return {...macro, fingerprint};
    }).sort((a, b) => a.name.localeCompare(b.name));
}

/** Catalog refresh never downloads or uploads a macro; opening one is a separate action. */
class MacroCatalog {
    constructor(fetchList, changed = () => {}) { this.fetchList = fetchList; this.changed = changed; this.items = []; this.generation = 0; }
    setPhone(fingerprint, cached = []) {
        this.generation++; this.fingerprint = fingerprint; this.loading = undefined;
        this.items = fingerprint ? decodeCatalog({protocol: 1, macros: cached}, fingerprint) : [];
        this.changed();
    }
    refresh() {
        if (!this.fingerprint) return Promise.resolve([]);
        if (this.loading) return this.loading;
        const fingerprint = this.fingerprint, generation = this.generation;
        const work = Promise.resolve().then(() => this.fetchList(fingerprint)).then(value => {
            if (generation !== this.generation) return this.items;
            this.items = decodeCatalog(value, fingerprint); this.changed(); return this.items;
        }).finally(() => { if (this.loading === work) this.loading = undefined; });
        this.loading = work;
        return work;
    }
}
module.exports = {MacroCatalog, decodeCatalog};
