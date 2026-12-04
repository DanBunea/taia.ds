import { test, expect } from '@playwright/test';
import { installConsoleGuard } from './helpers/console-guard';

installConsoleGuard();

// The server runs with TAIA_EXAMPLES_FAKE_WEATHER=1 (see scripts/e2e.clj):
// lookups answer from a table after ~700ms, and the refresher sends a REFRESH
// every 2s instead of 30s.
test('live weather: INIT answers with the spinner, the weather comes down the stream, the server refreshes it', async ({ page }) => {
  await page.goto('/ds/nds/home.home/home/init?example=live-weather&user=dora');

  // 1. one event, two renders: the spinner answers the INIT, then :loaded is pushed
  await expect(page.getByTestId('fetching')).toBeVisible();
  await expect(page.getByTestId('state')).toHaveText(':fetching');
  await expect(page.getByTestId('place')).toHaveText('Barcelona, Spain', { timeout: 10_000 });
  await expect(page.getByTestId('state')).toHaveText(':loaded');
  await expect(page.getByTestId('weather')).toContainText('connected');

  // 2. no click: the server's REFRESH goes through :fetching again
  await expect(page.getByTestId('weather')).toContainText('refreshed by the server', { timeout: 10_000 });
  await expect(page.getByTestId('place')).toHaveText('Barcelona, Spain');

  // 3. a search is one-shot (data-indicator while in flight), and the next
  //    refresh fetches the city just searched
  await page.getByTestId('pick-Oslo').click();
  await expect(page.getByTestId('busy')).toBeVisible();
  await expect(page.getByTestId('place')).toHaveText('Oslo, Norway', { timeout: 10_000 });
  await expect(page.getByTestId('weather')).toContainText('your search');
  await expect(page.getByTestId('weather')).toContainText('refreshed by the server', { timeout: 10_000 });
  await expect(page.getByTestId('place')).toHaveText('Oslo, Norway');
});

test('live weather: a refused lookup lands in :failed and a quick pick recovers', async ({ page }) => {
  await page.goto('/ds/nds/home.home/home/init?example=live-weather&user=erin');
  await expect(page.getByTestId('temperature')).toBeVisible({ timeout: 10_000 });

  await page.getByTestId('city').fill('Nowhere-in-particular');
  await page.getByTestId('search').click();
  await expect(page.getByTestId('error')).toHaveText("No place called 'Nowhere-in-particular' was found.", { timeout: 10_000 });
  await expect(page.getByTestId('state')).toHaveText(':failed');

  await page.getByTestId('pick-Lima').click();
  await expect(page.getByTestId('place')).toHaveText('Lima, Peru', { timeout: 10_000 });
  await expect(page.getByTestId('state')).toHaveText(':loaded');
});
