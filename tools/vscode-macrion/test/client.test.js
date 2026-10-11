// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
// localhost.key is a disposable, public test fixture. It never authenticates a real phone.
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const https = require('node:https');
const {X509Certificate, createHash} = require('node:crypto');
const {request} = require('../src/client');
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
test('VS Code request-agent replacement cannot bypass the pin gate or require a root CA', async t => {
    let requests = 0, received;
    const endpoint = await fixture(t, (req, res) => {
        requests++;
        const bytes = [];
        req.on('data', chunk => bytes.push(chunk));
        req.on('end', () => {
            received = {authorization: req.headers.authorization, body: JSON.parse(Buffer.concat(bytes))};
            res.end(JSON.stringify({protocol: 1, accepted: true}));
        });
    });
    const original = https.request;
    const replacement = new https.Agent({keepAlive: false});
    // Reproduce the relevant VS Code proxy-wrapper behavior for a non-localhost LAN
    // endpoint: replace the supplied Agent, even when the route ultimately is DIRECT.
    https.request = (options, handler) => original({...options, agent: replacement}, handler);
    try {
        // Prove this wrapper causes the reported failure with a self-signed server.
        await assert.rejects(new Promise((resolve, reject) => {
            const req = https.request({...endpoint, method: 'GET'}, resolve);
            req.on('error', reject); req.end();
        }), /self.signed certificate/i);
        assert.equal(requests, 0);

        assert.equal((await request(endpoint, 'test-token', 'POST', '/v1/pair', {code: 'test-grant'})).accepted, true);
        assert.deepEqual(received, {authorization: 'Bearer test-token', body: {code: 'test-grant'}});
        await assert.rejects(request({...endpoint, fingerprint: '0'.repeat(64)}, 'must-not-send',
            'POST', '/v1/pair', {code: 'must-not-send'}), /certificate changed/);
        assert.equal(requests, 1);
    } finally { https.request = original; replacement.destroy(); }
});
test('revision conflicts retain actionable status rather than pretending sync succeeded', async t => {
    const endpoint = await fixture(t, (_req, res) => { res.statusCode = 409; res.end(JSON.stringify({error: 'Newer revision'})); });
    await assert.rejects(request(endpoint, 'token', 'PUT', '/v1/macros/one', {}), error => error.status === 409 && error.message === 'Newer revision');
});
test('unresponsive phone times out without hanging the extension', async t => {
    const endpoint = await fixture(t, () => {});
    await assert.rejects(request(endpoint, 'token', 'GET', '/v1/macros', undefined, 100), /timed out/);
});
