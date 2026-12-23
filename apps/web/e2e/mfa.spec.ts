import { expect, test } from '@playwright/test';
import { fillCredentials, newAccount, openNav, registerWithOrganisation, totp } from './helpers';

test('two-step sign-in: set up, sign in with a code, refuse a replayed code, turn off', async ({ page }) => {
  test.setTimeout(150_000); // waits for fresh 30-second code steps
  const account = newAccount();
  await registerWithOrganisation(page, account);

  await openNav(page, 'Account');
  await page.getByRole('button', { name: 'Set up two-step sign-in' }).click();
  const key = (await page.locator('code').first().innerText()).replace(/\s/g, '');
  expect(key).toMatch(/^[A-Z2-7]{16,}$/);
  await expect(page.locator('code').nth(1)).toContainText('otpauth://totp/');

  const step = Math.floor(Date.now() / 1000 / 30);
  await page.getByLabel('Code from your authenticator app').fill(totp(key, step));
  await page.getByRole('button', { name: 'Turn on' }).click();
  // Turning it on signs every session out, this one included.
  await expect(page).toHaveURL(/\/login/, { timeout: 15_000 });

  await fillCredentials(page, account);
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await expect(page.getByRole('heading', { name: 'Two-step sign-in' })).toBeVisible();
  // The next step's code: inside the allowed drift and newer than the one used to turn it on.
  const next = totp(key, step + 1);
  await page.getByLabel('Authentication code').fill(next);
  await page.getByRole('button', { name: 'Verify and sign in' }).click();
  // Back where the sign-in ended (?next=/account), now with two-step sign-in on.
  await expect(page.getByRole('heading', { level: 1, name: 'Account' })).toBeVisible();
  await expect(page.getByText('Status:')).toContainText('On');

  // The same code a second time is refused.
  await page.getByRole('button', { name: 'Sign out' }).first().click();
  await expect(page).toHaveURL(/\/login/);
  await fillCredentials(page, account);
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await page.getByLabel('Authentication code').fill(next);
  await page.getByRole('button', { name: 'Verify and sign in' }).click();
  await expect(page.getByRole('alert').filter({ hasText: 'Code not accepted' })).toBeVisible();

  // Wait for a step that has not been used yet, sign in and turn it off with password and code.
  const waitMs = ((step + 2) * 30 - Date.now() / 1000) * 1000 + 500;
  if (waitMs > 0) await page.waitForTimeout(waitMs);
  await page.getByLabel('Authentication code').fill(totp(key));
  await page.getByRole('button', { name: 'Verify and sign in' }).click();
  await expect(page.getByRole('button', { name: 'Sign out' }).first()).toBeVisible();

  await openNav(page, 'Account');
  await expect(page.getByText('Status:')).toContainText('On');
  await page.getByLabel('Password').fill(account.password);
  const off = Math.floor(Date.now() / 1000 / 30) + 1;
  await page.getByLabel('Code from your authenticator app').fill(totp(key, off));
  await page.getByRole('button', { name: 'Turn off' }).click();
  await expect(page).toHaveURL(/\/login/, { timeout: 15_000 });
});
