import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';
import { newAccount, openNav, registerWithOrganisation } from './helpers';

// Automated WCAG 2.2 A/AA checks (axe-core) on every main page, in the colour scheme of each run, plus keyboard checks.
// axe finds roughly a third to a half of accessibility problems; it does not replace a manual screen-reader pass.

async function axe(page: Page, label: string) {
  const r = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa']).analyze();
  const summary = r.violations.map((v) => `${v.id} (${v.impact}): ${v.help} — ${v.nodes.slice(0, 3).map((n) => n.target.join(' ')).join(', ')}`);
  expect(summary, `axe violations on ${label}`).toEqual([]);
}

for (const scheme of ['light', 'dark'] as const) {
  test(`main pages have no axe WCAG 2.2 AA violations (${scheme})`, async ({ page }) => {
    test.setTimeout(120_000);
    await page.emulateMedia({ colorScheme: scheme, reducedMotion: 'reduce' });
    await page.goto('/login');
    await expect(page.getByRole('heading', { name: 'Sign in' })).toBeVisible();
    await axe(page, 'login');

    await registerWithOrganisation(page, newAccount());
    await axe(page, 'overview');
    for (const [nav, heading] of [['Instances', 'Instances'], ['Incidents', 'Incidents'], ['Replays', 'Replays'], ['Security', 'Security'], ['Account', 'Account']]) {
      await openNav(page, nav);
      await expect(page.getByRole('heading', { level: 1, name: heading })).toBeVisible();
      await expect(page.locator('[data-slot=skeleton]')).toHaveCount(0); // data loaded (the pages poll, so the network never idles)
      await axe(page, nav);
    }
    // A dialog, open.
    await openNav(page, 'Instances');
    await page.getByRole('button', { name: /Register instance/ }).first().click();
    await expect(page.getByRole('dialog')).toBeVisible();
    await axe(page, 'register-instance dialog');
    await page.keyboard.press('Escape');
    await expect(page.getByRole('dialog')).toBeHidden();
  });
}

test('keyboard: the skip link is first and moves focus to the content; focus is visible', async ({ page }) => {
  await registerWithOrganisation(page, newAccount());
  await page.keyboard.press('Tab');
  const skip = page.getByRole('link', { name: 'Skip to content' });
  await expect(skip).toBeFocused();
  await expect(skip).toBeVisible();
  await page.keyboard.press('Enter');
  await expect(page).toHaveURL(/#main$/);

  // Tab to the first navigation link and check that the focus indicator is drawn.
  const overview = page.getByRole('link', { name: 'Overview', exact: true });
  await overview.focus();
  const outline = await overview.evaluate((el) => getComputedStyle(el).outlineStyle + ' ' + getComputedStyle(el).outlineWidth);
  expect(outline).not.toMatch(/^none|0px$/);
});

// Opt-in: an incident with real evidence (charts, lock tree, query tables, report). Needs an existing account and incident:
// E2E_EMAIL, E2E_PASSWORD and E2E_INCIDENT_ID. Skipped when they are not set.
test('an incident with evidence: every tab has no axe violations and the charts have a table view', async ({ page }) => {
  const { E2E_EMAIL: email, E2E_PASSWORD: password, E2E_INCIDENT_ID: incident } = process.env;
  test.skip(!email || !password || !incident, 'set E2E_EMAIL, E2E_PASSWORD and E2E_INCIDENT_ID to run');
  test.setTimeout(120_000);
  for (const scheme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: scheme, reducedMotion: 'reduce' });
    await page.goto('/login?next=' + encodeURIComponent(`/incidents/${incident}`));
    await page.getByLabel('Email').fill(email!);
    await page.getByLabel('Password', { exact: true }).fill(password!);
    await page.getByRole('button', { name: 'Sign in', exact: true }).click();
    await expect(page.getByRole('tab', { name: 'Timeline' })).toBeVisible();
    await expect(page.locator('[data-slot=skeleton]')).toHaveCount(0);
    await axe(page, `timeline (${scheme})`);
    await page.getByRole('button', { name: 'Show data table' }).click();
    await expect(page.getByRole('table').first()).toBeVisible();
    await axe(page, `timeline table (${scheme})`);
    for (const tab of ['Locks', 'Queries', 'Report', 'AI']) {
      await page.getByRole('tab', { name: tab }).click();
      await expect(page.getByRole('tabpanel', { name: tab })).toBeVisible();
      await expect(page.locator('[data-slot=skeleton]')).toHaveCount(0);
      await axe(page, `${tab} (${scheme})`);
    }
    await page.getByRole('button', { name: 'Sign out' }).first().click();
    await expect(page).toHaveURL(/\/login/);
  }
});
