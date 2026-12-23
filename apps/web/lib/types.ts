// Shapes of the API's JSON, as documented in docs/api.md.
export type Role = 'ORGANISATION_ADMIN' | 'INVESTIGATOR' | 'VIEWER' | 'AUDITOR';
export type Org = { id: string; name: string; role: Role };
export type Instance = {
  id: string; name: string; host: string; port: number; database: string; username: string; sslmode: string;
  lastTestOk: boolean | null; lastTestAt: string | null; lastTestMessage: string | null;
  collecting: boolean; lastCollectAt: string | null; lastCollectError: string | null;
};
export type Incident = { id: string; instanceId: string; title: string; windowStart: string; windowEnd: string; createdAt: string };
export type Point = {
  id: string; seq: number; observedAt: string; hash: string;
  blockedSessions: number | null; longestXactSeconds: number | null; deadlocks: number | null;
};
export type GNode = {
  pid: number; depth: number; usename: string | null; state: string | null; waitEvent: string | null; xactSeconds: number | null;
  waitsFor: { locktype: string; mode: string; relation: string | null; kind: string; meaning: string } | null;
};
export type GEdge = { blocker: number; blocked: number; waitSeconds: number | null };
export type Graph = {
  evidenceId: string; observedAt: string; nodes: GNode[]; edges: GEdge[];
  roots: { pid: number; blockedTotal: number; longestChain: number[] }[]; cycles: number[][];
};
export type DepGraph = {
  snapshotsInWindow: number; snapshotsWithBlocking: number; peak: Graph | null;
  blockers: { pid: number; waitingSince: string | null; firstSeen: string; lastSeen: string; snapshots: number; maxBlocked: number }[];
  deadlocks: { counterFirst: number | null; counterLast: number | null; increases: { seq: number; observedAt: string; from: number; to: number }[] };
  notes: string[];
};
export type QRow = { queryId: string; calls: number; totalMs: number; meanMs: number; rows: number; sharePct: number };
export type QChange = {
  queryId: string; status: string; calls: number; meanMs: number; baselineMeanMs: number | null; ratio: number | null;
  impactMs: number; confidence: string; note: string;
};
export type QueryReport = {
  windowStart: string; windowEnd: string; baselineStart: string; snapshotsInWindow: number; snapshotsInBaseline: number;
  top: QRow[]; changes: QChange[]; notes: string[];
};
export type PlanSummary = {
  evidenceId: string; capturedAt: string; limitations: string;
  nodes: { nodeType: string; relation: string | null; index: string | null; planRows: number | null; totalCost: number | null; condition: string | null }[];
  findings: { finding: string; confidence: string; evidence: string; alternatives: string[]; nextStep: string }[];
};
export type Replay = {
  id: string; incidentId: string | null; scenario: string; seed: number; status: string; exact: boolean;
  createdAt: string; finishedAt: string | null; error: string | null;
};
export type Finding = {
  rule: string; title: string; confidence: string; basis: string; statement: string; evidenceIds: string[]; evidenceOmitted: number;
  firstSeen: string | null; lastSeen: string | null; alternatives: string[]; recommendations: string[]; limitations: string[];
};
export type RcReport = {
  sha256: string; sha256Ok: boolean;
  report: {
    reportId: string; generatedAt: string; incidentTitle: string; evidenceDigest: { snapshots: number; truncated: boolean; sha256: string };
    report: {
      engine: string; summary: string; findings: Finding[]; limitations: string[];
      checks: { rule: string; outcome: string; reason: string }[];
      coverage: { snapshots: number; maxGapSeconds: number | null; expectedIntervalSeconds: number };
      integrity: { ok: boolean; records: number; brokenAtSeq: number | null; problem: string | null };
    };
  };
};
export type AiStatus = { enabled: boolean; provider: string; model: string };
export type AiRow = {
  id: string; incidentId: string; provider: string; model: string; status: 'queued' | 'running' | 'done' | 'failed';
  createdAt: string; finishedAt: string | null; inputTokens: number; outputTokens: number;
  toolCalls: number; refusedCalls: number; error: string | null;
};
export type AiOutput = {
  summary: string; nextSteps: string[]; caveats: string[];
  findings: { statement: string; confidence: string; evidenceIds: string[]; droppedCitations: string[]; supported: boolean }[];
  diagnosticSql: { index: number; sql: string; purpose: string; review: 'proposed' | 'rejected'; reviewReason: string }[];
  validation: { droppedCitations: number; unsupportedFindings: number; rejectedSql: number; evidenceIdsSeen: number };
};
export type AiDetail = {
  investigation: AiRow; output: AiOutput | null; notice: string;
  sqlDecisions: { sqlIndex: number; decision: 'approved' | 'rejected'; note: string | null; decidedAt: string }[];
};
export type AiAudit = { id: number; at: string; kind: string; detailJson: string };
export type Verify = { ok: boolean; records: number; headHash?: string | null; brokenAtSeq?: number; problem?: string; prunedThroughSeq?: number };
export type Row = Record<string, string | number | boolean | null>;
export type Activity = { collectedAt: string; statementsNote?: string } & Record<string, Row[] | string | undefined>;

export type Member = { id: string; email: string; role: Role; createdAt: string };
export type SaKey = { id: string; prefix: string; createdAt: string; expiresAt: string; revokedAt: string | null; lastUsedAt: string | null };
export type ServiceAccount = { id: string; name: string; role: Role; createdAt: string; disabledAt: string | null; keys: SaKey[] };
export type SecurityStatus = {
  policyEngine: string; encryptionKeyId: string; credentialsOnOlderKeys: number; previousJwtSecretAccepted: boolean;
  metadataDbTlsRequired: boolean;
  tenantIsolation?: { rowLevelSecurity: boolean; restrictedRole: boolean; restrictedLogin: boolean; detail: string };
  evidenceRetention?: { retentionDays: number; partitions: number; oldestPartition: string | null; newestPartition: string | null; checkpoints: number };
  loginLockout: { failures: number; windowMinutes: number };
};
export type SecEvent = { seq: number; at: string; kind: string; actor: string | null; subject: string | null; ip: string | null; detailJson: string };
export type ChainCheck = { ok: boolean; checked: number; brokenAtSeq: number | null; problem: string | null };
export type Issued = { keyId: string; key: string; expiresAt: string; notice: string };
export type MfaStatus = { enabled: boolean; pending: boolean };
