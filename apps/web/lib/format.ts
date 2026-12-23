// One way to show times and numbers everywhere, so evidence from different screens lines up.
const dateTime = new Intl.DateTimeFormat(undefined, {
  year: 'numeric', month: 'short', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit',
});
const time = new Intl.DateTimeFormat(undefined, { hour: '2-digit', minute: '2-digit', second: '2-digit' });
const rel = new Intl.RelativeTimeFormat(undefined, { numeric: 'auto' });

export const fmtDateTime = (s: string | null | undefined) => (s ? dateTime.format(new Date(s)) : '');
export const fmtTime = (s: string | null | undefined) => (s ? time.format(new Date(s)) : '');

export function fmtAgo(s: string | null | undefined): string {
  if (!s) return 'never';
  const sec = Math.round((new Date(s).getTime() - Date.now()) / 1000);
  const abs = Math.abs(sec);
  if (abs < 60) return rel.format(sec, 'second');
  if (abs < 3600) return rel.format(Math.round(sec / 60), 'minute');
  if (abs < 86400) return rel.format(Math.round(sec / 3600), 'hour');
  return rel.format(Math.round(sec / 86400), 'day');
}

export function fmtDuration(seconds: number | null | undefined): string {
  if (seconds == null) return '';
  if (seconds < 60) return `${seconds.toFixed(seconds < 10 ? 1 : 0)} s`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)} min ${Math.round(seconds % 60)} s`;
  return `${Math.floor(seconds / 3600)} h ${Math.round((seconds % 3600) / 60)} min`;
}

export const fmtNum = (n: number | null | undefined, digits = 0) =>
  n == null ? '' : n.toLocaleString(undefined, { maximumFractionDigits: digits, minimumFractionDigits: digits });

export const roleLabel: Record<string, string> = {
  ORGANISATION_ADMIN: 'Administrator', INVESTIGATOR: 'Investigator', VIEWER: 'Viewer', AUDITOR: 'Auditor',
};
