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

const STATE_DIR = path.join(os.homedir(), '.antigravity-remote');
const AUTH_FILE = path.join(STATE_DIR, 'bridge-auth.json');

export class AuthManager {
  private token: string;
  private pairing: PairingCode;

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
    return this.pairing;
  }

  public getActivePairingCode(): PairingCode {
    if (Date.now() > this.pairing.expiresAt) {
      return this.generatePairingCode();
    }
    return this.pairing;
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
