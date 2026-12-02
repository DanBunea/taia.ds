import { test, expect, Page } from '@playwright/test';
import path from 'node:path';

// The reconnect watchdog on its own: no Datastar, no server. The page holds
// one marked element and sse-reconnect.js; the test plays the `datastar-fetch`
// events Datastar would dispatch, in the order Datastar dispatches them, and
// counts the `ds-reconnect`s the watchdog fires. Time is Playwright's fake
// clock, so "2 s later" is a `runFor`.
const WATCHDOG = path.resolve(__dirname, '../../components/datastar/resources/datastar/js/sse-reconnect.js');

async function watchdogPage(page: Page) {
  await page.clock.install();
  await page.setContent('<div id="mount" data-on:ds-reconnect="reconnect()"></div>');
  await page.evaluate(() => {
    (window as any).reconnects = 0;
    document.getElementById('mount')!.addEventListener('ds-reconnect', () => {
      (window as any).reconnects += 1;
    });
  });
  await page.addScriptTag({ path: WATCHDOG });
}

// One Datastar fetch event on the marked element (or a stand-in for another fetch's element).
async function fetchEvent(page: Page, type: string) {
  await page.evaluate((t) => {
    document.dispatchEvent(
      new CustomEvent('datastar-fetch', { detail: { type: t, el: document.getElementById('mount') } }),
    );
  }, type);
}

const reconnects = (page: Page) => page.evaluate(() => (window as any).reconnects as number);

test('watchdog: a stream that ends is reconnected once, 2 s later', async ({ page }) => {
  await watchdogPage(page);
  await fetchEvent(page, 'started');
  await fetchEvent(page, 'finished');

  await page.clock.runFor(1_000);
  expect(await reconnects(page)).toBe(0);
  await page.clock.runFor(1_500);
  expect(await reconnects(page)).toBe(1);
  await page.clock.runFor(60_000);
  expect(await reconnects(page)).toBe(1);
});

// Retries exhausted: Datastar dispatches "retries-failed" and then "finished"
// for the same request. Reacting to both reconnected twice, and the second
// reconnect replaced the first one's live stream.
test('watchdog: retries exhausted ("retries-failed", then "finished") reconnects once', async ({ page }) => {
  await watchdogPage(page);
  await fetchEvent(page, 'started');
  await fetchEvent(page, 'retries-failed');
  await fetchEvent(page, 'finished');

  await page.clock.runFor(60_000);
  expect(await reconnects(page)).toBe(1);
});

// A new request on the element aborts its live one, and Datastar
// (RC8 and 1.0.x alike) dispatches the NEW request's "started" before the OLD
// one's "finished". The new stream is alive: nothing must reconnect.
test('watchdog: a replaced stream ("started" new before "finished" old) does not reconnect', async ({ page }) => {
  await watchdogPage(page);
  await fetchEvent(page, 'started'); // S1, the live stream
  await fetchEvent(page, 'started'); // S2 replaces it…
  await fetchEvent(page, 'finished'); // …and only then does S1 report it is done

  await page.clock.runFor(60_000);
  expect(await reconnects(page)).toBe(0);
});

// Two deaths within the delay (the reconnect itself died at once): two timers,
// one reconnect — the newest.
test('watchdog: a reconnect that dies at once is reconnected once more, not twice', async ({ page }) => {
  await watchdogPage(page);
  await fetchEvent(page, 'started');
  await fetchEvent(page, 'finished'); // death → timer A
  await page.clock.runFor(500);
  await fetchEvent(page, 'started');
  await fetchEvent(page, 'finished'); // a fetch that died at once → timer B

  await page.clock.runFor(60_000);
  expect(await reconnects(page)).toBe(1);
});

// Datastar can dispatch "finished" with no "started" (a fetch that fails before
// it starts). The count must not go negative, or the next live stream would
// count as dead.
test('watchdog: a stray "finished" does not make a live stream look dead later', async ({ page }) => {
  await watchdogPage(page);
  await fetchEvent(page, 'finished'); // stray
  await page.clock.runFor(60_000);
  const before = await reconnects(page);

  await fetchEvent(page, 'started'); // S1
  await fetchEvent(page, 'started'); // S2 replaces it
  await fetchEvent(page, 'finished'); // S1
  await page.clock.runFor(60_000);
  expect(await reconnects(page)).toBe(before);
});

// The server closed the stream because another connection took its
// place (another tab of the same user), and said so first. Reconnecting would
// take the connection back: the element goes dormant until the user returns.
test('watchdog: a superseded stream goes dormant, and wakes on focus', async ({ page }) => {
  await watchdogPage(page);
  await fetchEvent(page, 'started');
  await fetchEvent(page, 'datastar-nds-superseded');
  await fetchEvent(page, 'finished');

  await page.clock.runFor(60_000);
  expect(await reconnects(page)).toBe(0);

  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  expect(await reconnects(page)).toBe(1);
  // awake again: a second focus does nothing
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  expect(await reconnects(page)).toBe(1);
});

test('watchdog: a dormant element wakes when its tab becomes visible', async ({ page }) => {
  await watchdogPage(page);
  await fetchEvent(page, 'started');
  await fetchEvent(page, 'datastar-nds-superseded');
  await fetchEvent(page, 'finished');
  await page.clock.runFor(60_000);

  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  expect(await reconnects(page)).toBe(1);
});

// The element re-opened its own connection with another URL: the server
// supersedes the OLD stream, but the element's new one is alive. Not dormant —
// and when that new stream dies later, it is reconnected as usual.
test('watchdog: superseded while a newer fetch runs on the element → not dormant', async ({ page }) => {
  await watchdogPage(page);
  await fetchEvent(page, 'started'); // S1
  await fetchEvent(page, 'started'); // S2, another URL
  await fetchEvent(page, 'datastar-nds-superseded'); // on S1
  await fetchEvent(page, 'finished'); // S1
  await page.clock.runFor(60_000);
  expect(await reconnects(page)).toBe(0);

  await fetchEvent(page, 'finished'); // S2 dies
  await page.clock.runFor(2_500);
  expect(await reconnects(page)).toBe(1);
});

test('watchdog: a new fetch on a dormant element (a click) wakes it without a reconnect', async ({ page }) => {
  await watchdogPage(page);
  await fetchEvent(page, 'started');
  await fetchEvent(page, 'datastar-nds-superseded');
  await fetchEvent(page, 'finished');
  await fetchEvent(page, 'started'); // the element re-opened the connection itself

  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  expect(await reconnects(page)).toBe(0);
});
