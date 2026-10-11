// Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const https = require('node:https');
const tls = require('node:tls');
const crypto = require('node:crypto');
const MAX_BYTES = 24 * 1024 * 1024;

function parsePairing(text) {
    const url = new URL(text.trim());
    if (url.protocol !== 'macrion:' || url.username || url.password || url.hash || (url.pathname && url.pathname !== '/')) throw Error('Use the pairing link shown on the phone.');
    const fingerprint = url.searchParams.get('fingerprint') || '';
    const code = url.searchParams.get('code');
    const port = Number(url.port);
    if (!url.hostname || !Number.isInteger(port) || port < 1 || port > 65535 || !/^[a-f0-9]{64}$/.test(fingerprint) || (code !== null && !/^\d{6}$/.test(code))) throw Error('Invalid Macrion pairing link.');
    return {host: url.hostname, port, fingerprint, code};
}

/** Pin the certificate before giving HTTPS a connected socket: no code/token crosses an untrusted connection. */
function request(endpoint, token, method, path, payload, timeout = 15000) {
    return new Promise((resolve, reject) => {
        const body = payload === undefined ? undefined : Buffer.from(JSON.stringify(payload));
        if (body && body.length > MAX_BYTES) return reject(Error('Macro exceeds the transfer size limit.'));
        const agent = new https.Agent({keepAlive: false});
        agent.createConnection = (options, callback) => {
            let finished = false;
            const finish = (error, socket) => { if (!finished) { finished = true; callback(error, socket); } };
            const socket = tls.connect({...options, rejectUnauthorized: false});
            socket.setTimeout(timeout, () => socket.destroy(Error('Phone connection timed out.')));
            socket.once('error', error => finish(error));
            socket.once('secureConnect', () => {
                const certificate = socket.getPeerCertificate().raw;
                const pin = certificate && crypto.createHash('sha256').update(certificate).digest('hex');
                if (pin !== endpoint.fingerprint) { const error = Error('Phone certificate changed. Pair again from the phone.'); finish(error); socket.destroy(); }
                else finish(null, socket);
            });
            // Do not return the socket; the Agent must wait for the verified callback.
        };
        const headers = {'Accept': 'application/json'};
        if (token) headers.Authorization = `Bearer ${token}`;
        if (body) { headers['Content-Type'] = 'application/json'; headers['Content-Length'] = body.length; }
        const req = https.request({host: endpoint.host, port: endpoint.port, method, path, headers, agent}, response => {
            const chunks = []; let size = 0;
            response.on('data', chunk => { size += chunk.length; if (size > MAX_BYTES) response.destroy(Error('Phone response is too large.')); else chunks.push(chunk); });
            response.on('error', reject);
            response.on('end', () => {
                try {
                    const value = JSON.parse(Buffer.concat(chunks).toString('utf8'));
                    if (response.statusCode !== 200) { const error = Error(value.error || `Phone returned ${response.statusCode}`); error.status = response.statusCode; throw error; }
                    if (value.protocol !== 1) throw Error('Unsupported Macrion connection version.');
                    resolve(value);
                } catch (error) { reject(error); }
                finally { agent.destroy(); }
            });
        });
        req.setTimeout(timeout, () => req.destroy(Error('Phone connection timed out.')));
        req.once('error', error => { agent.destroy(); reject(error); });
        req.end(body);
    });
}
module.exports = {parsePairing, request, MAX_BYTES};
