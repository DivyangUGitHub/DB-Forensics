import { createHmac, randomBytes } from 'node:crypto';
import { expect, type Page } from '@playwright/test';

export type Account = { email: string; password: string; org: string };

/** A fresh account for one test file, so tests never depend on each other or on existing data. */
export function newAccount(): Account {
  const id = `${Date.now().toString(36)}-${randomBytes(4).toString('hex')}`;
  return { email: `e2e-${id}@example.test`, password: `e2e-${randomBytes(12).toString('hex')}`, org: `E2E ${id}` };
}

export async function fillCredentials(page: Page, a: Pick<Account, 'email' | 'password'>) {
  await page.getByLabel('Email').fill(a.email);
  await page.getByLabel('Password', { exact: true }).fill(a.password);
}

/** Registers through the UI, creates the organisation and waits for the overview. */
export async function registerWithOrganisation(page: Page, a: Account) {
  await page.goto('/login');
  await page.getByRole('button', { name: 'No account yet? Create one' }).click();
  await expect(page.getByRole('heading', { name: 'Create an account' })).toBeVisible();
  await fillCredentials(page, a);
  await page.getByRole('button', { name: 'Create account and sign in' }).click();
  await expect(page.getByRole('heading', { name: 'Create your organisation' })).toBeVisible();
  await page.getByLabel('Organisation name').fill(a.org);
  await page.getByRole('button', { name: 'Create organisation' }).click();
  await expect(page.getByRole('heading', { level: 1, name: a.org })).toBeVisible();
}

export async function signIn(page: Page, a: Pick<Account, 'email' | 'password'>) {
  await page.goto('/login');
  await fillCredentials(page, a);
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
}

export async function openNav(page: Page, name: string) {
  const menu = page.getByRole('button', { name: 'Open navigation' });
  if (await menu.isVisible()) await menu.click();
  await page.getByRole('link', { name, exact: true }).first().click();
}

/** RFC 6238 code (HMAC-SHA1, 30 s, 6 digits) for a base32 secret: what an authenticator app would show. */
export function totp(secret: string, step = Math.floor(Date.now() / 1000 / 30)): string {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = '';
  for (const ch of secret.replace(/[\s=]/g, '').toUpperCase()) bits += alphabet.indexOf(ch).toString(2).padStart(5, '0');
  const key = Buffer.from(bits.match(/.{8}/g)!.map((b) => parseInt(b, 2)));
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(step));
  const h = createHmac('sha1', key).update(msg).digest();
  const o = h[h.length - 1] & 0xf;
  return String((h.readUInt32BE(o) & 0x7fffffff) % 1_000_000).padStart(6, '0');
}
