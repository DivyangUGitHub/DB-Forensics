import { expect, test, type Page } from '@playwright/test';
import { newAccount, openNav, registerWithOrganisation } from './helpers';

// At 320 CSS px nothing may need sideways scrolling of the whole page (WCAG 2.2 SC 1.4.10 Reflow). Wide data tables
// scroll inside their own container, which the criterion allows.

async function noPageOverflow(page: Page, label: string) {
  const { scroll, client } = await page.evaluate(() => ({ scroll: document.documentElement.scrollWidth, client: document.documentElement.clientWidth }));
  expect(scroll, `${label}: page is ${scroll}px wide in a ${client}px viewport`).toBeLessThanOrEqual(client);
}

test('every page reflows at 320 px and navigation works from the menu', async ({ page }) => {
  await page.goto('/login');
  await expect(page.getByRole('heading', { name: 'Sign in' })).toBeVisible();
  await noPageOverflow(page, 'login');

  await registerWithOrganisation(page, newAccount());
  await noPageOverflow(page, 'overview');
  await expect(page.getByRole('button', { name: 'Open navigation' })).toBeVisible();

  for (const nav of ['Instances', 'Incidents', 'Replays', 'Security', 'Account']) {
    await openNav(page, nav);
    await expect(page.getByRole('heading', { level: 1, name: nav })).toBeVisible();
    await expect(page.getByRole('dialog')).toBeHidden();
    await noPageOverflow(page, nav);
  }
});
