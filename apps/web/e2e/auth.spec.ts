import { expect, test } from '@playwright/test';
import { newAccount, openNav, registerWithOrganisation, signIn } from './helpers';

const account = newAccount();

test.describe.configure({ mode: 'serial' });

test('a new user registers, creates an organisation and lands on the overview', async ({ page }) => {
  await registerWithOrganisation(page, account);
  await expect(page.getByText('Instances', { exact: true }).first()).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Recent incidents' })).toBeVisible();
});

test('the sign-in survives a reload through the httpOnly refresh cookie only', async ({ page, context }) => {
  await signIn(page, account);
  await expect(page.getByRole('heading', { level: 1, name: account.org })).toBeVisible();

  const cookies = await context.cookies();
  const refresh = cookies.find((c) => c.name === 'dbf_refresh');
  expect(refresh, 'refresh cookie').toBeDefined();
  expect(refresh!.httpOnly).toBe(true);
  expect(refresh!.sameSite).toBe('Strict');
  expect(refresh!.path).toBe('/session');
  // Nothing session-related is readable by page scripts.
  expect(await page.evaluate(() => document.cookie)).not.toContain('dbf_refresh');
  expect(await page.evaluate(() => JSON.stringify({ ...localStorage }) + JSON.stringify({ ...sessionStorage }))).not.toMatch(/eyJ/);

  await page.reload();
  await expect(page.getByRole('heading', { level: 1, name: account.org })).toBeVisible();

  await openNav(page, 'Instances');
  await expect(page).toHaveURL(/\/instances$/);
  await expect(page.getByRole('heading', { level: 1, name: 'Instances' })).toBeVisible();
});

test('signing out ends the session and protected pages redirect to sign-in', async ({ page, context }) => {
  await signIn(page, account);
  await expect(page.getByRole('heading', { level: 1, name: account.org })).toBeVisible();
  await page.getByRole('button', { name: 'Sign out' }).first().click();
  await expect(page).toHaveURL(/\/login/);
  expect((await context.cookies()).find((c) => c.name === 'dbf_refresh')).toBeUndefined();

  await page.goto('/security');
  await expect(page).toHaveURL(/\/login\?next=%2Fsecurity/);
  await expect(page.getByRole('heading', { name: 'Sign in' })).toBeVisible();
});

test('a wrong password is refused without saying which part was wrong', async ({ page }) => {
  await signIn(page, { email: account.email, password: 'not-the-password-1' });
  const alert = page.getByRole('alert').filter({ hasText: 'Could not sign in' });
  await expect(alert).toContainText('Could not sign in');
  await expect(alert).toContainText(/invalid credentials/i);
  await expect(page).toHaveURL(/\/login/);
});

test('the next parameter cannot send a signed-in user to another site', async ({ page }) => {
  await page.goto('/login?next=//evil.example/steal');
  await page.getByLabel('Email').fill(account.email);
  await page.getByLabel('Password', { exact: true }).fill(account.password);
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await expect(page.getByRole('heading', { level: 1, name: account.org })).toBeVisible();
  expect(new URL(page.url()).host).toBe(new URL(test.info().project.use.baseURL!).host);
});
