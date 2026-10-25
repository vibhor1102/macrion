// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const parameters = require('../typings/resource-parameters.json');
const KEY = /^[A-Za-z0-9_-]{1,64}$/;
const identifier = char => !!char && /[\p{L}\p{N}_]/u.test(char);

function memberBefore(source, end) {
    let index = end - 1;
    const spaces = () => { while (index >= 0 && /\s/.test(source[index])) index--; };
    spaces(); const nameEnd = index + 1;
    while (index >= 0 && identifier(source[index])) index--;
    const name = source.slice(index + 1, nameEnd);
    if (!name) return;
    spaces(); if (source[index--] !== '.') return;
    spaces(); const receiverEnd = index + 1;
    while (index >= 0 && identifier(source[index])) index--;
    const receiver = source.slice(index + 1, receiverEnd);
    let path;
    if (receiver === 'screen') {
        spaces(); if (source[index--] !== '.') return;
        spaces(); const macroEnd = index + 1;
        while (index >= 0 && identifier(source[index])) index--;
        if (source.slice(index + 1, macroEnd) !== 'macro') return;
        path = `screen.${name}`;
    } else if (receiver === 'macro') path = name;
    else return;
    spaces();
    if (source[index] === '.') return;
    return path;
}

const argumentBefore = (source, frame, end) => source.slice(frame.argumentStart, end)
    .replace(/#.*$/gm, '').replace(/\\\n/g, '').trim();
const resourceKind = frame => Object.hasOwn(parameters, frame?.name) ? parameters[frame.name] : undefined;

/** Lexical context only: never execute a macro or interpret arbitrary expressions. */
function resourceContext(source, offset) {
    const end = Math.max(0, Math.min(offset, source.length)), brackets = [];
    let quote, triple = false, comment = false, resource;
    for (let index = 0; index < end; index++) {
        const char = source[index];
        if (comment) { if (char === '\n') comment = false; continue; }
        if (quote) {
            if (char === '\\') { index++; continue; }
            if (char === quote && (!triple || index + 2 < end && source.slice(index, index + 3) === quote.repeat(3))) {
                if (triple) index += 2;
                quote = undefined; resource = undefined;
            } else if (char === '\n' && !triple) { quote = undefined; resource = undefined; }
            continue;
        }
        if (char === '#') { comment = true; continue; }
        if (char === '"' || char === "'") {
            quote = char;
            triple = index + 2 < source.length && source.slice(index, index + 3) === char.repeat(3);
            const frame = brackets.at(-1), directKind = resourceKind(frame);
            const kind = frame?.elements || (!directKind?.sequence ? directKind : undefined);
            if (!triple && kind) {
                const argument = argumentBefore(source, frame, index);
                if (frame.elements ? /^[rRuU]?$/.test(argument) :
                    [kind.parameter, ...(kind.additionalParameters || [])].some(name =>
                        new RegExp(`^${name}\\s*=\\s*[rRuU]?$`).test(argument)) ||
                    frame.argumentIndex === 0 && /^[rRuU]?$/.test(argument)) {
                    resource = {kind, start: index + 1, quote};
                }
            }
            if (triple) index += 2;
        } else if ('([{'.includes(char)) {
            const parent = brackets.at(-1), kind = resourceKind(parent);
            const argument = parent ? argumentBefore(source, parent, index) : undefined;
            const elements = kind?.sequence && char !== '{' &&
                (new RegExp(`^${kind.parameter}\\s*=\\s*$`).test(argument) || parent.argumentIndex === 0 && argument === '')
                ? kind : undefined;
            brackets.push({bracket: char, name: char === '(' ? memberBefore(source, index) : undefined,
                argumentStart: index + 1, argumentIndex: 0, elements});
        } else if (char === ',') {
            const frame = brackets.at(-1);
            if (frame) { frame.argumentStart = index + 1; frame.argumentIndex++; }
        } else if (')]}'.includes(char)) {
            if (brackets.at(-1)?.bracket === {')': '(', ']': '[', '}': '{'}[char]) brackets.pop();
        }
    }
    if (!resource || !quote || comment) return;
    const prefix = source.slice(resource.start, end);
    if (/[\\\r\n]/.test(prefix)) return;
    let finish = end;
    while (finish < source.length && source[finish] !== quote && !/[\\\r\n]/.test(source[finish])) finish++;
    if (source[finish] === '\\') return;
    return {...resource, prefix, end: finish + (source[finish] === quote ? 1 : 0)};
}

function resourceSuggestions(resources, context) {
    const collection = resources?.[context.kind.collection];
    if (!Array.isArray(collection) || collection.length > 128) return [];
    const prefix = context.prefix.toLowerCase();
    return collection.flatMap(resource => {
        const key = resource?.[context.kind.key], name = resource?.name;
        if (typeof key !== 'string' || !KEY.test(key) || typeof name !== 'string' || !name.trim() || name.length > 160) return [];
        if (!key.toLowerCase().startsWith(prefix) && !name.toLowerCase().startsWith(prefix)) return [];
        return [{key, name, label: context.kind.label, text: key + context.quote,
            filter: key.toLowerCase().startsWith(prefix) ? key : name}];
    }).sort((a, b) => a.name.localeCompare(b.name) || a.key.localeCompare(b.key));
}

/** Register alongside Pylance; this provider only supplies owned-resource literals. */
function registerResourceCompletion(vscode, projectRoot, readResources) {
    return vscode.languages.registerCompletionItemProvider({language: 'python', scheme: 'file'}, {
        async provideCompletionItems(document, position, token) {
            const version = document.version;
            const context = resourceContext(document.getText(), document.offsetAt(position));
            if (!context) return;
            const root = await projectRoot(document.uri);
            if (!root || token.isCancellationRequested) return;
            try {
                const resources = await readResources(root);
                if (token.isCancellationRequested || document.version !== version) return;
                const start = document.positionAt(context.start), end = document.positionAt(context.end);
                if (start.line !== end.line) return;
                return resourceSuggestions(resources, context).map(resource => {
                    const item = new vscode.CompletionItem({label: resource.name, description: resource.key}, vscode.CompletionItemKind.Value);
                    item.detail = `${resource.label} · ${resource.key}`;
                    item.documentation = `Owned ${resource.label.toLowerCase()} resource. Inserts its stable key; renaming the resource keeps this reference valid.`;
                    item.filterText = resource.filter;
                    item.insertText = resource.text;
                    item.range = new vscode.Range(start, end);
                    return item;
                });
            } catch { return; } // An unfinished resource draft must not interrupt Python editing.
        },
    }, '"', "'");
}
module.exports = {resourceContext, resourceSuggestions, registerResourceCompletion};
