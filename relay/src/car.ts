import type { Env } from "./env";

// Car frames carry text between the driver and their agents. They ride their own
// socket role, so a car message is never itself parsed as a phone RPC. Agents can
// still use the normal phone tools, gated by the phone's existing safety controls.

export const CAR_MAX_BOT = 64;
export const CAR_MAX_TEXT = 2000;
export const CAR_MAX_ID = 64;
export const CAR_INBOX_KEEP = 200;
export const CAR_OUTBOX_KEEP = 50;
export const CAR_KEEP_MS = 24 * 60 * 60 * 1000;
export const CAR_WEBHOOK_TIMEOUT_MS = 10_000;
/** Spoken time further ahead than this is clock skew, not a real future. */
export const CAR_FUTURE_SKEW_MS = 60_000;
export const CAR_MAX_AGE_DEFAULT_SECONDS = 300;

export interface CarSay {
  id: string;
  bot: string;
  text: string;
  /** Epoch ms when the driver spoke. Missing when the frame did not carry a valid sentAt. */
  sentAt?: number;
}

export interface CarReply {
  bot: string;
  text: string;
  replyTo?: string;
}

export interface CarTiming {
  receivedAt: number;
  spokenAt: number;
  ageMs: number;
  ageSeconds: number;
  stale: boolean;
}

export interface CarWebhookContext {
  room: string;
  origin: string;
  /** When the relay received the frame, epoch ms. Also exposed as `at` and `receivedAt`. */
  at: number;
  /** When the driver spoke, epoch ms. Defaults to `at`. */
  spokenAt?: number;
  stale?: boolean;
}

const CONTROL = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g;

function cleanString(value: unknown, max: number): string | null {
  if (typeof value !== "string") return null;
  const cleaned = value.replace(CONTROL, "").trim();
  if (cleaned.length === 0 || cleaned.length > max) return null;
  return cleaned;
}

/** Epoch ms, or undefined when the value is not a finite positive integer. */
export function parseSentAt(value: unknown): number | undefined {
  if (typeof value !== "number") return undefined;
  if (!Number.isSafeInteger(value) || value <= 0) return undefined;
  return value;
}

export function parseCarSay(value: unknown): CarSay | null {
  if (!value || typeof value !== "object") return null;
  const v = value as Record<string, unknown>;
  if (v.type !== "car.say") return null;
  const id = cleanString(v.id, CAR_MAX_ID);
  const bot = cleanString(v.bot, CAR_MAX_BOT);
  const text = cleanString(v.text, CAR_MAX_TEXT);
  if (!id || !bot || !text) return null;
  const sentAt = parseSentAt(v.sentAt);
  return sentAt === undefined ? { id, bot, text } : { id, bot, text, sentAt };
}

export function parseCarReply(value: unknown): CarReply | null {
  if (!value || typeof value !== "object") return null;
  const v = value as Record<string, unknown>;
  const bot = cleanString(v.bot, CAR_MAX_BOT);
  const text = cleanString(v.text, CAR_MAX_TEXT);
  if (!bot || !text) return null;
  if (v.replyTo === undefined || v.replyTo === null) return { bot, text };
  const replyTo = cleanString(v.replyTo, CAR_MAX_ID);
  if (!replyTo) return null;
  return { bot, text, replyTo };
}

/**
 * Positive integer seconds from CAR_MAX_AGE_SECONDS. Missing, blank, zero,
 * negative, and non-integers all fall back to 300.
 */
export function carMaxAgeSeconds(env: Env): number {
  const raw = (env.CAR_MAX_AGE_SECONDS ?? "").trim();
  if (!/^[0-9]+$/.test(raw)) return CAR_MAX_AGE_DEFAULT_SECONDS;
  const parsed = Number(raw);
  if (!Number.isSafeInteger(parsed) || parsed <= 0) return CAR_MAX_AGE_DEFAULT_SECONDS;
  return parsed;
}

export function carMaxAgeMs(env: Env): number {
  return carMaxAgeSeconds(env) * 1000;
}

export function ageSecondsBetween(laterMs: number, earlierMs: number): number {
  const delta = laterMs - earlierMs;
  if (delta <= 0) return 0;
  return Math.floor(delta / 1000);
}

/** spokenAt falls back to receivedAt. A sentAt more than 60s in the future is clamped. */
export function carTiming(sentAt: number | undefined, receivedAt: number, maxAgeMs: number): CarTiming {
  let spokenAt = sentAt ?? receivedAt;
  if (spokenAt > receivedAt + CAR_FUTURE_SKEW_MS) spokenAt = receivedAt;
  const ageMs = receivedAt - spokenAt;
  return {
    receivedAt,
    spokenAt,
    ageMs,
    ageSeconds: ageSecondsBetween(receivedAt, spokenAt),
    stale: ageMs > maxAgeMs,
  };
}

export function webhookTarget(env: Env): URL | null {
  const raw = (env.CAR_WEBHOOK_URL ?? "").trim();
  if (!raw) return null;
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    return null;
  }
  if (url.protocol === "https:") return url;
  if (url.protocol === "http:" && (url.hostname === "localhost" || url.hostname === "127.0.0.1")) return url;
  return null;
}

/**
 * Builds the outbound webhook request for one car.say. Pure, so tests can check
 * the exact wire format without network access. Stale messages are not forwarded;
 * callers still pass stale:false so receivers can rely on the field.
 */
export function buildWebhookRequest(env: Env, say: CarSay, context: CarWebhookContext): Request | null {
  const target = webhookTarget(env);
  if (!target) return null;
  const headers = new Headers({ "content-type": "application/json", "user-agent": "abridge-relay/car" });
  const key = (env.CAR_WEBHOOK_KEY ?? "").trim();
  if (key) {
    const header = (env.CAR_WEBHOOK_AUTH_HEADER ?? "").trim() || "Authorization";
    const schemeRaw = env.CAR_WEBHOOK_AUTH_SCHEME;
    const scheme = schemeRaw === undefined ? "Bearer" : schemeRaw.trim();
    const value = scheme === "" || scheme.toLowerCase() === "none" ? key : `${scheme} ${key}`;
    headers.set(header, value);
  }
  const receivedAt = context.at;
  const spokenAt = context.spokenAt ?? receivedAt;
  const body = {
    type: "car.say",
    id: say.id,
    bot: say.bot,
    text: say.text,
    message: `[Car chat for ${say.bot}] ${say.text}`,
    at: new Date(receivedAt).toISOString(),
    sentAt: new Date(spokenAt).toISOString(),
    sentAtMs: spokenAt,
    receivedAt: new Date(receivedAt).toISOString(),
    ageSeconds: ageSecondsBetween(receivedAt, spokenAt),
    stale: context.stale === true,
    room: context.room,
    replyUrl: context.origin ? `${context.origin}/v1/room/${context.room}/car/reply` : "",
  };
  return new Request(target.toString(), { method: "POST", headers, body: JSON.stringify(body) });
}
