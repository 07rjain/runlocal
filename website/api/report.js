'use strict';

/**
 * In-app AI output report endpoint for RunLocal (Google Play AI-Generated Content policy).
 * Deployed as a Vercel Serverless Function at /api/report.
 *
 * Required Vercel environment variables:
 *   TELEGRAM_BOT_TOKEN  - Bot token from @BotFather
 *   TELEGRAM_CHAT_ID    - Target chat or channel ID that receives reports
 *
 * Receives only user-submitted metadata (reason, model, outputType, appVersion, optional note).
 * Never receives chat history, prompts, images, or user identifiers.
 */

const ALLOWED_REASONS = new Map([
  ['harmful', 'Harmful or dangerous'],
  ['hate_or_harassment', 'Hate speech or harassment'],
  ['sexually_explicit', 'Sexually explicit'],
  ['inaccurate_or_other', 'Inaccurate or other issue'],
]);

const ALLOWED_OUTPUT_TYPES = new Set(['text', 'image']);
const MAX_BODY_BYTES = 4096;
const RATE_WINDOW_MS = 10 * 60 * 1000;
const RATE_MAX_REQUESTS = 5;
const rateBuckets = new Map();

function sanitize(value, maxLength) {
  if (typeof value !== 'string') return '';
  return value
    .replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, '')
    .trim()
    .slice(0, maxLength);
}

function clientIp(req) {
  const forwarded = req.headers && req.headers['x-forwarded-for'];
  if (typeof forwarded === 'string' && forwarded.trim()) {
    return forwarded.split(',')[0].trim();
  }
  return (req.socket && req.socket.remoteAddress) || 'unknown';
}

function checkRateLimit(ip, now = Date.now()) {
  if (rateBuckets.size > 500) {
    for (const [key, timestamps] of rateBuckets.entries()) {
      const recent = timestamps.filter((t) => now - t < RATE_WINDOW_MS);
      if (recent.length === 0) rateBuckets.delete(key);
      else rateBuckets.set(key, recent);
    }
  }
  const history = (rateBuckets.get(ip) || []).filter((t) => now - t < RATE_WINDOW_MS);
  if (history.length >= RATE_MAX_REQUESTS) {
    rateBuckets.set(ip, history);
    return false;
  }
  history.push(now);
  rateBuckets.set(ip, history);
  return true;
}

async function readBody(req) {
  if (req.body && typeof req.body === 'object' && !Buffer.isBuffer(req.body)) {
    const serialized = JSON.stringify(req.body);
    if (Buffer.byteLength(serialized, 'utf8') > MAX_BODY_BYTES) {
      throw Object.assign(new Error('Payload too large.'), { statusCode: 413 });
    }
    return req.body;
  }
  if (typeof req.body === 'string') {
    if (Buffer.byteLength(req.body, 'utf8') > MAX_BODY_BYTES) {
      throw Object.assign(new Error('Payload too large.'), { statusCode: 413 });
    }
    return JSON.parse(req.body);
  }
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > MAX_BODY_BYTES) {
      throw Object.assign(new Error('Payload too large.'), { statusCode: 413 });
    }
    chunks.push(chunk);
  }
  return JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
}

function validateReport(payload) {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    return { error: 'Invalid JSON payload.' };
  }
  const reason = sanitize(payload.reason, 40).toLowerCase();
  if (!ALLOWED_REASONS.has(reason)) {
    return { error: 'Unsupported report reason.' };
  }
  const outputType = sanitize(payload.outputType, 20).toLowerCase();
  if (!ALLOWED_OUTPUT_TYPES.has(outputType)) {
    return { error: 'Unsupported output type.' };
  }
  const model = sanitize(payload.model, 120) || 'unknown';
  const appVersion = sanitize(payload.appVersion, 40) || 'unknown';
  const note = sanitize(payload.note, 500);
  return {
    report: {
      reason,
      reasonLabel: ALLOWED_REASONS.get(reason),
      outputType,
      model,
      appVersion,
      note,
    },
  };
}

function formatTelegramMessage(report) {
  const lines = [
    'RunLocal AI Output Report',
    `Reason: ${report.reasonLabel} (${report.reason})`,
    `Output type: ${report.outputType}`,
    `Model: ${report.model}`,
    `App version: ${report.appVersion}`,
  ];
  if (report.note) {
    lines.push('', 'User note:', report.note);
  }
  return lines.join('\n');
}

async function handler(req, res) {
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('Content-Type', 'application/json; charset=utf-8');

  if (req.method !== 'POST') {
    res.setHeader('Allow', 'POST');
    return res.status(405).json({ ok: false, error: 'Method not allowed.' });
  }

  const token = (process.env.TELEGRAM_BOT_TOKEN || '').trim();
  const chatId = (process.env.TELEGRAM_CHAT_ID || '').trim();
  if (!token || !chatId) {
    return res.status(503).json({ ok: false, error: 'Reporting service is not configured yet.' });
  }

  if (!checkRateLimit(clientIp(req))) {
    return res.status(429).json({ ok: false, error: 'Too many reports submitted. Please try again later.' });
  }

  let payload;
  try {
    payload = await readBody(req);
  } catch (err) {
    const status = err && err.statusCode ? err.statusCode : 400;
    return res.status(status).json({ ok: false, error: status === 413 ? 'Report is too large.' : 'Invalid JSON body.' });
  }

  const { report, error } = validateReport(payload);
  if (error) {
    return res.status(400).json({ ok: false, error });
  }

  const text = formatTelegramMessage(report);
  try {
    const response = await fetch(`https://api.telegram.org/bot${token}/sendMessage`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        chat_id: chatId,
        text,
        disable_web_page_preview: true,
      }),
    });
    if (!response.ok) {
      return res.status(502).json({ ok: false, error: 'Could not deliver report right now.' });
    }
    return res.status(200).json({ ok: true });
  } catch (_) {
    return res.status(502).json({ ok: false, error: 'Could not reach report delivery service.' });
  }
}

module.exports = handler;
module.exports.validateReport = validateReport;
module.exports.formatTelegramMessage = formatTelegramMessage;
module.exports.checkRateLimit = checkRateLimit;
