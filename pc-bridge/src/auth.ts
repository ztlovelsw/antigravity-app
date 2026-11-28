import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import type { Request, Response, NextFunction } from 'express';

export interface AuthState {
  token: string;
  createdAt: string;
}

export interface PairingCode {
  code: string;
  expiresAt: number;
}

export interface PairingRateLimitStatus {
  allowed: boolean;
  retryAfterSec: number;
}

interface PairingAttemptRecord {
  failures: number;
  windowStartedAt: number;
  lockedUntil: number;
}

const STATE_DIR = path.join(os.homedir(), '.antigravity-remote');
const AUTH_FILE = path.join(STATE_DIR, 'bridge-auth.json');
const PAIR_WINDOW_MS = 5 * 60 * 1000;
const PAIR_MAX_ATTEMPTS = 5;
const PAIR_LOCK_SHORT_MS = 60 * 1000;
const PAIR_LOCK_LONG_MS = 5 * 60 * 1000;

export class AuthManager {
  private token: string;
  private pairing: PairingCode;
  private pairingAttempts = new Map<string, PairingAttemptRecord>();
  private consecutiveGlobalFailures = 0;

  constructor() {
    fs.mkdirSync(STATE_DIR, { recursive: true });
    this.token = this.loadOrCreateToken();
    this.pairing = this.generatePairingCode();
  }

  private loadOrCreateToken(): string {
    if (process.env.AGY_BRIDGE_TOKEN && process.env.AGY_BRIDGE_TOKEN.trim().length >= 16) {
      return process.env.AGY_BRIDGE_TOKEN.trim();
    }
    try {
      if (fs.existsSync(AUTH_FILE)) {
        const parsed = JSON.parse(fs.readFileSync(AUTH_FILE, 'utf8')) as AuthState;
        if (parsed.token && parsed.token.length >= 24) {
          return parsed.token;
        }
      }
    } catch {
      // recreate below
    }
    const token = crypto.randomBytes(24).toString('base64url');
    const state: AuthState = { token, createdAt: new Date().toISOString() };
    fs.writeFileSync(AUTH_FILE, JSON.stringify(state, null, 2), { mode: 0o600 });
    return token;
  }

  public getToken(): string {
    return this.token;
  }

  public rotateToken(): string {
    this.token = crypto.randomBytes(24).toString('base64url');
    const state: AuthState = { token: this.token, createdAt: new Date().toISOString() };
    fs.writeFileSync(AUTH_FILE, JSON.stringify(state, null, 2), { mode: 0o600 });
    return this.token;
  }

  public generatePairingCode(ttlMs = 10 * 60 * 1000): PairingCode {
    const num = crypto.randomInt(0, 1_000_000);
    const code = String(num).padStart(6, '0');
    this.pairing = {
      code,
      expiresAt: Date.now() + ttlMs,
    };
    this.consecutiveGlobalFailures = 0;
    return this.pairing;
  }

  public getActivePairingCode(): PairingCode {
    if (Date.now() > this.pairing.expiresAt) {
      return this.generatePairingCode();
    }
    return this.pairing;
  }

  public checkPairingRateLimit(clientKey: string): PairingRateLimitStatus {
    const now = Date.now();
    const rec = this.pairingAttempts.get(clientKey);
    if (!rec) return { allowed: true, retryAfterSec: 0 };
    if (rec.lockedUntil > now) {
      return {
        allowed: false,
        retryAfterSec: Math.max(1, Math.ceil((rec.lockedUntil - now) / 1000)),
      };
    }
    if (now - rec.windowStartedAt > PAIR_WINDOW_MS) {
      this.pairingAttempts.delete(clientKey);
    }
    return { allowed: true, retryAfterSec: 0 };
  }

  public recordPairingFailure(clientKey: string): void {
    const now = Date.now();
    const prev = this.pairingAttempts.get(clientKey);
    const rec: PairingAttemptRecord =
      prev && now - prev.windowStartedAt <= PAIR_WINDOW_MS
        ? { ...prev, failures: prev.failures + 1 }
        : { failures: 1, windowStartedAt: now, lockedUntil: 0 };

    if (rec.failures >= PAIR_MAX_ATTEMPTS * 2) {
      rec.lockedUntil = now + PAIR_LOCK_LONG_MS;
    } else if (rec.failures >= PAIR_MAX_ATTEMPTS) {
      rec.lockedUntil = now + PAIR_LOCK_SHORT_MS;
    }
    this.pairingAttempts.set(clientKey, rec);

    this.consecutiveGlobalFailures += 1;
    if (this.consecutiveGlobalFailures >= 10) {
      // Rotate pairing code after sustained brute-force attempts
      this.generatePairingCode();
    }
  }

  public resetPairingFailures(clientKey: string): void {
    this.pairingAttempts.delete(clientKey);
    this.consecutiveGlobalFailures = 0;
  }

  public verifyPairingCode(code: string): boolean {
    const clean = code.replace(/\s|-/g, '');
    if (Date.now() > this.pairing.expiresAt) return false;
    if (clean.length !== 6) return false;
    return crypto.timingSafeEqual(
      Buffer.from(clean, 'utf8'),
      Buffer.from(this.pairing.code, 'utf8')
    );
  }

  public verifyToken(candidate: string | undefined): boolean {
    if (!candidate) return false;
    const a = Buffer.from(candidate, 'utf8');
    const b = Buffer.from(this.token, 'utf8');
    if (a.length !== b.length) return false;
    return crypto.timingSafeEqual(a, b);
  }

  public middleware = (req: Request, res: Response, next: NextFunction): void => {
    const authHeader = req.headers.authorization;
    const bearer = authHeader?.startsWith('Bearer ') ? authHeader.slice(7).trim() : undefined;
    const queryToken = typeof req.query.token === 'string' ? req.query.token : undefined;
    if (this.verifyToken(bearer || queryToken)) {
      next();
      return;
    }
    res.status(401).json({
      error: 'Unauthorized',
      message: 'Valid Bearer token required. Pair via QR code or 6-digit pairing code.',
    });
  };
}
