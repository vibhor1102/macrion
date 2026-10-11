// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
// localhost.key is a disposable, public test fixture. It never authenticates a real phone.
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const https = require('node:https');
const {X509Certificate, createHash} = require('node:crypto');
const {parsePairing, request} = require('../src/client');
const cert = fs.readFileSync(path.join(__dirname, 'localhost.crt'));
const key = fs.readFileSync(path.join(__dirname, 'localhost.key'));
const fingerprint = createHash('sha256').update(new X509Certificate(cert).raw).digest('hex');
async function fixture(t, handler) {
    const server = https.createServer({key, cert}, handler);
    server.on('tlsClientError', () => {});
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    t.after(() => new Promise(resolve => { server.close(resolve); server.closeAllConnections(); }));
    return {host: '127.0.0.1', port: server.address().port, fingerprint};
}
test('pairing link retains explicit certificate identity and validates credentials', () => {
    assert.deepEqual(parsePairing(`macrion://192.168.1.1:54321?fingerprint=${fingerprint}&code=123456`), {host: '192.168.1.1', port: 54321, fingerprint, code: '123456'});
    for (const value of ['http://phone', `macrion://phone:12?fingerprint=${fingerprint}&code=3`, `macrion://user@phone:12?fingerprint=${fingerprint}`]) assert.throws(() => parsePairing(value));
});
test('matching certificate sends pairing code and receives versioned reply', async t => {
    let received;
    const endpoint = await fixture(t, (req, res) => {
        const bytes = []; req.on('data', value => bytes.push(value)); req.on('end', () => { received = JSON.parse(Buffer.concat(bytes)); res.end(JSON.stringify({protocol: 1, token: 'paired'})); });
    });
    assert.equal((await request(endpoint, null, 'POST', '/v1/pair', {code: '123456'})).token, 'paired');
    assert.deepEqual(received, {code: '123456'});
});
test('wrong certificate sends no HTTP request or pairing secret', async t => {
    let requests = 0;
    const endpoint = await fixture(t, (_req, res) => { requests++; res.end('{}'); });
    await assert.rejects(request({...endpoint, fingerprint: '0'.repeat(64)}, 'secret-token', 'POST', '/v1/pair', {code: '123456'}), /certificate changed/);
    assert.equal(requests, 0);
});
test('revision conflicts retain actionable status rather than pretending sync succeeded', async t => {
    const endpoint = await fixture(t, (_req, res) => { res.statusCode = 409; res.end(JSON.stringify({error: 'Newer revision'})); });
    await assert.rejects(request(endpoint, 'token', 'PUT', '/v1/macros/one', {}), error => error.status === 409 && error.message === 'Newer revision');
});
test('unresponsive phone times out without hanging the extension', async t => {
    const endpoint = await fixture(t, () => {});
    await assert.rejects(request(endpoint, 'token', 'GET', '/v1/macros', undefined, 100), /timed out/);
});
