// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const https = require('node:https');
const {X509Certificate, createHash} = require('node:crypto');
const {isIP} = require('node:net');
const {Bonjour} = require('bonjour-service');
const {request} = require('./client');

function localAddress(address) {
    address = address?.replace(/^::ffff:/, '');
    if (isIP(address) === 4) {
        const [a, b] = address.split('.').map(Number);
        return a === 10 || a === 127 || (a === 172 && b >= 16 && b <= 31) ||
            (a === 192 && b === 168) || (a === 169 && b === 254);
    }
    return isIP(address) === 6 && /^(::1$|f[cd]|fe[89ab])/i.test(address);
}

function invitation(value, remoteAddress) {
    const host = remoteAddress?.replace(/^::ffff:/, '');
    if (!localAddress(host)) throw Error('Connect from the same local network.');
    const phone = value?.phone;
    if (value?.protocol !== 1 || !/^[a-f0-9]{64}$/.test(value.code) ||
        !phone || !/^[a-f0-9]{64}$/.test(phone.fingerprint) ||
        !Number.isInteger(phone.port) || phone.port < 1 || phone.port > 65535 ||
        typeof phone.name !== 'string' || !phone.name.trim() || phone.name.length > 80 || /[\x00-\x1f\x7f]/.test(phone.name)) {
        throw Error('Invalid Macrion connection request.');
    }
    // Never follow a caller-supplied host: the callback goes to the requesting phone.
    return {endpoint: {host, port: phone.port, fingerprint: phone.fingerprint, name: phone.name}, code: value.code};
}

async function identity(secrets) {
    const stored = await secrets.get('macrion.desktop.identity');
    if (stored) {
        const value = JSON.parse(stored);
        if (Date.parse(new X509Certificate(value.cert).validTo) > Date.now()) return value;
    }
    const until = new Date(); until.setFullYear(until.getFullYear() + 10);
    const generated = await require('selfsigned').generate([{name: 'commonName', value: 'Macrion VS Code'}],
        {keySize: 2048, algorithm: 'sha256', notAfterDate: until});
    const value = {key: generated.private, cert: generated.cert};
    await secrets.store('macrion.desktop.identity', JSON.stringify(value));
    return value;
}

/** A small approval-only listener. Macro storage and execution remain on the phone. */
async function startReceiver({credentials, name, approve, connected, settled = () => {}, onError = () => {},
    pairPhone = request, advertise = true, host, approvalTimeout = 60000}) {
    let pending = false, disposed = false, bonjour, publication;
    const sockets = new Set(), cancellations = new Set();
    const attempts = [];
    const fingerprint = createHash('sha256').update(new X509Certificate(credentials.cert).raw).digest('hex');
    const reply = (res, status, value) => {
        if (res.destroyed) return;
        res.writeHead(status, {'Content-Type': 'application/json', 'Cache-Control': 'no-store', 'Connection': 'close'});
        res.end(JSON.stringify({protocol: 1, ...value}));
    };
    const server = https.createServer({...credentials, minVersion: 'TLSv1.2'}, async (req, res) => {
        if (req.method !== 'POST' || req.url !== '/v1/connect') return reply(res, 404, {error: 'Unknown connection operation.'});
        if (pending || disposed) return reply(res, 409, {error: 'Another phone is waiting for approval.'});
        if (req.headers['transfer-encoding'] || !/^\d+$/.test(req.headers['content-length'] || '') ||
            Number(req.headers['content-length']) > 8192) return reply(res, 400, {error: 'Invalid connection request size.'});
        pending = true;
        try {
            const chunks = []; let size = 0;
            for await (const chunk of req) {
                size += chunk.length;
                if (size > 8192) throw Error('Connection request is too large.');
                chunks.push(chunk);
            }
            const parsed = JSON.parse(new TextDecoder('utf-8', {fatal: true}).decode(Buffer.concat(chunks)));
            const {endpoint, code} = invitation(parsed, req.socket.remoteAddress);
            const now = Date.now();
            while (attempts.length && attempts[0] < now - 60000) attempts.shift();
            if (attempts.length >= 3) return reply(res, 429, {error: 'Too many connection requests. Try again shortly.'});
            attempts.push(now);
            let timer, cancel;
            const cancelled = new Promise(resolve => { cancel = () => resolve(false); cancellations.add(cancel); timer = setTimeout(cancel, approvalTimeout); });
            res.once('close', cancel);
            let accepted;
            try { accepted = await Promise.race([approve(endpoint), cancelled]); }
            finally { clearTimeout(timer); cancellations.delete(cancel); res.off('close', cancel); }
            if (!accepted || disposed || res.destroyed) return reply(res, 403, {error: 'Connection declined or approval timed out.'});
            const result = await pairPhone(endpoint, null, 'POST', '/v1/pair', {code});
            if (!/^[a-f0-9]{64}$/.test(result.token)) throw Error('Invalid phone credential.');
            if (disposed || res.destroyed) return;
            await connected(endpoint, result.token);
            reply(res, 200, {accepted: true});
        } catch (error) {
            onError(error);
            reply(res, 400, {error: error.message || 'Cannot connect this phone.'});
        } finally { pending = false; settled(); }
    });
    server.maxConnections = 16;
    server.headersTimeout = 5000; server.requestTimeout = 10000;
    server.on('connection', socket => { sockets.add(socket); socket.setTimeout(90000, () => socket.destroy()); socket.on('close', () => sockets.delete(socket)); });
    server.on('tlsClientError', () => {});
    server.on('clientError', (_error, socket) => socket.destroy());
    await new Promise((resolve, reject) => { server.once('error', reject); server.listen(0, host, resolve); });
    server.on('error', onError);
    const port = server.address().port;
    try {
        if (advertise) {
            bonjour = new Bonjour({}, onError);
            let label = '';
            for (const character of name) { if (Buffer.byteLength(label + character) > 60) break; label += character; }
            publication = bonjour.publish({name: label, type: 'macrion-code', port, txt: {protocol: '1', fingerprint}});
            publication.on('error', onError);
        }
    } catch (error) { server.close(); bonjour?.destroy(); throw error; }
    return {port, fingerprint, dispose() {
        if (disposed) return;
        disposed = true;
        for (const cancel of cancellations) cancel();
        publication?.stop(); bonjour?.destroy();
        server.close(); for (const socket of sockets) socket.destroy();
    }};
}
module.exports = {startReceiver, identity, invitation, localAddress};
