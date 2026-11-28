import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

export interface BridgeSecurityPolicy {
  allowTerminal: boolean;
  allowSkipPermissions: boolean;
  allowHostBrowse: boolean;
}

export interface BridgeSecurityPolicyPatch {
  allowTerminal?: boolean;
  allowSkipPermissions?: boolean;
  allowHostBrowse?: boolean;
}

export interface SecurityAuditEntry {
  timestamp: string;
  action: string;
  deviceId: string;
  deviceName?: string;
  workspace?: string;
  detail?: string;
  allowed: boolean;
}

const DEFAULT_STATE_DIR = path.join(os.homedir(), '.antigravity-remote');
const MAX_AUDIT_ENTRIES = 100;

function parseBoolEnv(val: string | undefined): boolean | undefined {
  if (val === undefined) return undefined;
  const lower = val.trim().toLowerCase();
  if (lower === '1' || lower === 'true' || lower === 'yes' || lower === 'on') return true;
  if (lower === '0' || lower === 'false' || lower === 'no' || lower === 'off') return false;
  return undefined;
}

export class SecurityPolicyManager {
  private readonly stateDir: string;
  private readonly policyFile: string;
  private policy: BridgeSecurityPolicy;
  private auditLog: SecurityAuditEntry[] = [];

  constructor(options: { stateDir?: string; cliOverrides?: BridgeSecurityPolicyPatch } = {}) {
    this.stateDir = options.stateDir ?? DEFAULT_STATE_DIR;
    this.policyFile = path.join(this.stateDir, 'bridge-security.json');
    fs.mkdirSync(this.stateDir, { recursive: true });
    this.policy = this.loadPolicy(options.cliOverrides ?? {});
  }

  private loadPolicy(cliOverrides: BridgeSecurityPolicyPatch): BridgeSecurityPolicy {
    let saved: Partial<BridgeSecurityPolicy> = {};
    try {
      if (fs.existsSync(this.policyFile)) {
        saved = JSON.parse(fs.readFileSync(this.policyFile, 'utf8')) as Partial<BridgeSecurityPolicy>;
      }
    } catch {
      saved = {};
    }

    const envTerminal = parseBoolEnv(process.env.AGY_ALLOW_TERMINAL);
    const envSkipPerms = parseBoolEnv(process.env.AGY_ALLOW_SKIP_PERMISSIONS);
    const envHostBrowse = parseBoolEnv(process.env.AGY_ALLOW_HOST_BROWSE);

    return {
      allowTerminal: cliOverrides.allowTerminal ?? envTerminal ?? Boolean(saved.allowTerminal ?? false),
      allowSkipPermissions:
        cliOverrides.allowSkipPermissions ?? envSkipPerms ?? Boolean(saved.allowSkipPermissions ?? false),
      allowHostBrowse: cliOverrides.allowHostBrowse ?? envHostBrowse ?? Boolean(saved.allowHostBrowse ?? true),
    };
  }

  private persist(): void {
    fs.mkdirSync(this.stateDir, { recursive: true });
    fs.writeFileSync(this.policyFile, JSON.stringify(this.policy, null, 2) + '\n', {
      encoding: 'utf8',
      mode: 0o600,
    });
  }

  public getPolicy(): BridgeSecurityPolicy {
    return { ...this.policy };
  }

  public updatePolicy(patch: BridgeSecurityPolicyPatch): BridgeSecurityPolicy {
    if (typeof patch.allowTerminal === 'boolean') {
      this.policy.allowTerminal = patch.allowTerminal;
    }
    if (typeof patch.allowSkipPermissions === 'boolean') {
      this.policy.allowSkipPermissions = patch.allowSkipPermissions;
    }
    if (typeof patch.allowHostBrowse === 'boolean') {
      this.policy.allowHostBrowse = patch.allowHostBrowse;
    }
    this.persist();
    return this.getPolicy();
  }

  public recordAudit(entry: Omit<SecurityAuditEntry, 'timestamp'>): void {
    const full: SecurityAuditEntry = {
      timestamp: new Date().toISOString(),
      ...entry,
    };
    this.auditLog.push(full);
    if (this.auditLog.length > MAX_AUDIT_ENTRIES) {
      this.auditLog.splice(0, this.auditLog.length - MAX_AUDIT_ENTRIES);
    }
    const status = full.allowed ? 'ALLOW' : 'DENY';
    console.info(
      `[Audit][${status}] action=${full.action} device=${full.deviceId}` +
        (full.workspace ? ` workspace=${full.workspace}` : '') +
        (full.detail ? ` detail=${full.detail.slice(0, 140)}` : '')
    );
  }

  public getRecentAuditEntries(limit = 30): SecurityAuditEntry[] {
    return this.auditLog.slice(-Math.max(1, Math.min(limit, MAX_AUDIT_ENTRIES))).reverse();
  }
}
