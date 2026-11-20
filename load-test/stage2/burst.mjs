import { readFileSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import { setTimeout as delay } from 'node:timers/promises';

function abandon(holder) {
    return new Promise(resolve => {
        const sentAt = new Date().toISOString();
        const request = http.request({
            hostname: '127.0.0.1', port: 18180,
            path: '/api/v1/reservations/' + encodeURIComponent(holder.reservationId) + '/abandonment',
            method: 'POST', agent: false, timeout: 5000,
            headers: {
                'X-Buyer-Id': holder.buyerId, 'X-Queue-Token': holder.token,
                'Idempotency-Key': holder.buyerId + '-abandon',
                'Content-Length': '0',
            },
        }, response => {
            const receivedAt = new Date().toISOString();
            let body = '';
            response.setEncoding('utf8').on('data', chunk => { body += chunk; });
            response.on('end', () => {
                resolve({reservationId: holder.reservationId, sentAt, receivedAt, status: response.statusCode, body});
            });
            response.on('error', error => {
                resolve({reservationId: holder.reservationId, sentAt, receivedAt, error: error.message});
            });
        });
        request.on('timeout', () => request.destroy(new Error('abandonment timeout')));
        request.on('error', error => {
            resolve({reservationId: holder.reservationId, sentAt, receivedAt: new Date().toISOString(), error: error.message});
        });
        request.end();
    });
}

const [target, output] = process.argv.slice(2);
const holders = JSON.parse(readFileSync(0, 'utf8').replace(/^\uFEFF/, ''));
const missedBy = Date.now() - Number(target);
if (!Number.isFinite(missedBy) || missedBy > 250 || holders.length !== 10) throw new Error('Invalid or missed burst dispatch');
if (missedBy < 0) await delay(-missedBy);
const requests = await Promise.all(holders.map(abandon));
writeFileSync(output, JSON.stringify({targetMs: Number(target), requests}, null, 2));
