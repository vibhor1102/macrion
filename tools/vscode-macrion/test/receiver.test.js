// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const https = require('node:https');
const {X509Certificate, createHash, createPrivateKey, createPublicKey} = require('node:crypto');
const {startReceiver, invitation, localAddress, identity} = require('../src/receiver');
const {request} = require('../src/client');
const cert = fs.readFileSync(path.join(__dirname, 'localhost.crt'));
const key = fs.readFileSync(path.join(__dirname, 'localhost.key'));
const fingerprint = createHash('sha256').update(new X509Certificate(cert).raw).digest('hex');
const code = 'a'.repeat(64), token = 'b'.repeat(64);
function body(port = 1234) { return {protocol: 1, phone: {name: 'Test phone', fingerprint, port}, code}; }
async function receiver(t, options) {
    const instance = await startReceiver({credentials: {key, cert}, name: 'Test VS Code', advertise: false, host: '127.0.0.1', ...options});
    t.after(() => instance.dispose());
    return {host: '127.0.0.1', ...instance};
}
test('invitation uses the actual requester, rejecting unsupported versions and unsafe fields', () => {
    const value = {...body(), phone: {...body().phone, host: 'attacker.invalid'}};
    assert.equal(invitation(value, '::ffff:192.168.1.2').endpoint.host, '192.168.1.2');
    assert.throws(() => invitation(body(), '8.8.8.8'));
    assert.throws(() => invitation({...body(), code: '123456'}, '127.0.0.1'));
    assert.throws(() => invitation({...body(), protocol: 2}, '127.0.0.1'));
    assert.throws(() => invitation({...body(), phone: {...body().phone, name: 'Spoof\nname'}}, '127.0.0.1'));
    assert.throws(() => invitation(body(0), '127.0.0.1'));
    assert.equal(localAddress('fe80::1'), true);
    assert.equal(localAddress('2001:4860:4860::8888'), false);
});
test('Accept performs a pinned phone handshake before storing credentials', async t => {
    let claimed, stored;
    const phone = https.createServer({key, cert}, (req, res) => {
        const chunks = []; req.on('data', chunk => chunks.push(chunk)); req.on('end', () => {
            claimed = {method: req.method, route: req.url, body: JSON.parse(Buffer.concat(chunks))};
            res.end(JSON.stringify({protocol: 1, token}));
        });
    });
    await new Promise(resolve => phone.listen(0, '127.0.0.1', resolve));
    t.after(() => { phone.close(); phone.closeAllConnections(); });
    const endpoint = await receiver(t, {approve: async () => true, connected: async (phone, secret) => { stored = {phone, secret}; }});
    assert.equal((await request(endpoint, null, 'POST', '/v1/connect', body(phone.address().port))).accepted, true);
    assert.deepEqual(claimed, {method: 'POST', route: '/v1/pair', body: {code}});
    assert.equal(stored.phone.host, '127.0.0.1'); assert.equal(stored.secret, token);
});
test('Reject never claims a phone or stores credentials', async t => {
    const endpoint = await receiver(t, {approve: async () => false,
        connected: async () => assert.fail('Rejected connection stored credentials'),
        pairPhone: async () => assert.fail('Rejected connection contacted phone')});
    await assert.rejects(request(endpoint, null, 'POST', '/v1/connect', body()), error => error.status === 403);
});
test('approval timeout and late acceptance never authorize the phone', async t => {
    let accept;
    const endpoint = await receiver(t, {approvalTimeout: 25, approve: () => new Promise(resolve => { accept = resolve; }),
        connected: async () => assert.fail('Expired connection stored credentials'),
        pairPhone: async () => assert.fail('Expired connection contacted phone')});
    await assert.rejects(request(endpoint, null, 'POST', '/v1/connect', body()), error => error.status === 403);
    accept(true);
    await new Promise(resolve => setImmediate(resolve));
});
test('one pending request blocks duplicate prompts and disconnect cancels approval', async t => {
    let prompted;
    const ready = new Promise(resolve => { prompted = resolve; });
    let prompts = 0;
    const endpoint = await receiver(t, {approve: () => { prompts++; prompted(); return new Promise(() => {}); }, connected: async () => assert.fail('Unapproved')});
    const waiting = request(endpoint, null, 'POST', '/v1/connect', body()).catch(error => error);
    await ready;
    await assert.rejects(request(endpoint, null, 'POST', '/v1/connect', body()), error => error.status === 409);
    assert.equal(prompts, 1);
    endpoint.dispose();
    assert.ok(await waiting instanceof Error);
});
test('wrong desktop certificate prevents invitation and confirmation prompt', async t => {
    const endpoint = await receiver(t, {approve: async () => assert.fail('Wrong certificate prompted'), connected: async () => assert.fail('Wrong certificate authorized')});
    await assert.rejects(request({...endpoint, fingerprint: '0'.repeat(64)}, null, 'POST', '/v1/connect', body()), /certificate changed/);
});
test('invalid phone certificate after Accept does not store a credential', async t => {
    let requests = 0;
    const phone = https.createServer({key, cert}, (_req, res) => { requests++; res.end('{}'); });
    phone.on('tlsClientError', () => {});
    await new Promise(resolve => phone.listen(0, '127.0.0.1', resolve));
    t.after(() => { phone.close(); phone.closeAllConnections(); });
    const endpoint = await receiver(t, {approve: async () => true, connected: async () => assert.fail('Wrong phone certificate stored credentials')});
    const value = body(phone.address().port); value.phone.fingerprint = '0'.repeat(64);
    await assert.rejects(request(endpoint, null, 'POST', '/v1/connect', value), /certificate changed/);
    assert.equal(requests, 0);
});
test('desktop identity is generated once and its private key matches its certificate', async () => {
    const saved = new Map(); let writes = 0;
    const secrets = {get: async key => saved.get(key), store: async (key, value) => { saved.set(key, value); writes++; }};
    const first = await identity(secrets), second = await identity(secrets);
    assert.deepEqual(second, first); assert.equal(writes, 1);
    const certificate = new X509Certificate(first.cert);
    assert.equal(certificate.checkPrivateKey(createPrivateKey(first.key)), true);
    assert.deepEqual(certificate.publicKey.export({type: 'spki', format: 'der'}), createPublicKey(first.key).export({type: 'spki', format: 'der'}));
});
