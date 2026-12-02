import { test, expect } from '@playwright/test';
import { collectConsoleErrors } from './helpers/console-guard';
import { trackConnections } from './helpers/connections';

// A connected component with two ways in. The count is the tab's (its
// :memory, round-tripped through data-signals); a click is a one-shot POST
// to /ds/nds/, and the nds-connect stream stays open for server events. (The other
// way in, a server event — send-event!, e.g. from the REPL — is covered by the
// live counter block of web_test.clj.)
test('live counter: one-shot clicks next to an open stream; the count is the tab\'s', async ({ page }) => {
  const errors = collectConsoleErrors(page);

  await page.goto('/ds/nds/home.home/home/init?example=live-counter&user=alice');
  // the count arrives over the stream (INIT render), so visible == connected
  await expect(page.getByTestId('count')).toHaveText('0');

  await page.getByTestId('inc').click();
  await expect(page.getByTestId('count')).toHaveText('1');
  await page.getByTestId('inc').click();
  await expect(page.getByTestId('count')).toHaveText('2');

  await page.getByTestId('reset').click();
  await expect(page.getByTestId('count')).toHaveText('0');

  expect(errors(), 'console').toEqual([]);
});

// Nothing is kept on the server: each tab counts on its own.
test('live counter: two users count independently', async ({ browser }) => {
  const alice = await (await browser.newContext()).newPage();
  const bob = await (await browser.newContext()).newPage();
  const aliceErrors = collectConsoleErrors(alice);
  const bobErrors = collectConsoleErrors(bob);

  await alice.goto('/ds/nds/home.home/home/init?example=live-counter&user=alice');
  await bob.goto('/ds/nds/home.home/home/init?example=live-counter&user=bob');
  await expect(alice.getByTestId('count')).toHaveText('0');
  await expect(bob.getByTestId('count')).toHaveText('0');

  await alice.getByTestId('inc').click();
  await alice.getByTestId('inc').click();
  await expect(alice.getByTestId('count')).toHaveText('2');
  await expect(bob.getByTestId('count')).toHaveText('0');

  expect(aliceErrors(), 'alice console').toEqual([]);
  expect(bobErrors(), 'bob console').toEqual([]);
  await alice.context().close();
  await bob.context().close();
});

// The reconnect watchdog (sse-reconnect.js) re-dispatches ds-reconnect on the
// element that opened the connection. The marker sits on a wrapper: on #live1
// itself the first render's morph would drop it. A reconnect is a new
// connection whose INIT starts from the tab's signals, so the count stays.
test('live counter: ds-reconnect on the mount re-opens the connection; the count survives', async ({ page }) => {
  const errors = collectConsoleErrors(page);

  await page.goto('/ds/nds/home.home/home/init?example=live-counter&user=carol');
  await expect(page.getByTestId('count')).toHaveText('0');
  await expect(page.locator('#live1-mount')).toHaveAttribute('data-on:ds-reconnect', /nds-connect/);

  await page.getByTestId('inc').click();
  await expect(page.getByTestId('count')).toHaveText('1');

  const reopened = page.waitForRequest(
    (r) => r.method() === 'POST' && r.url().includes('/ds/nds-connect/live.live-counter/live1/init'),
  );
  await page.locator('#live1-mount').dispatchEvent('ds-reconnect');
  await reopened;
  await expect(page.getByTestId('count')).toHaveText('1');

  await page.getByTestId('inc').click();
  await expect(page.getByTestId('count')).toHaveText('2');

  expect(errors(), 'console').toEqual([]);
});

// Connections, counted. A reconnect bug never shows in the UI (every
// reconnect re-renders the same count), so these tests count the page's
// nds-connect requests instead (helpers/connections.ts).

// Re-opening a LIVE stream used to make the watchdog reconnect again 2 s
// later, and again, forever — the new request's "started" arrives before the
// replaced one's "finished", so the watchdog never saw the takeover.
test('live counter: a reconnect on a live stream happens once, not every 2 s', async ({ page }) => {
  const errors = collectConsoleErrors(page);
  const conns = trackConnections(page);

  await page.goto('/ds/nds/home.home/home/init?example=live-counter&user=erin');
  await expect(page.getByTestId('count')).toHaveText('0');
  expect(conns.opened()).toBe(1);

  await page.locator('#live1-mount').dispatchEvent('ds-reconnect');
  // three watchdog periods: a loop would have reconnected about three times by now
  await page.waitForTimeout(6_500);
  console.log(`reconnect on a live stream: ${conns.opened()} connections opened in 6.5 s, ${conns.open()} open`);
  expect(conns.opened()).toBe(2);
  expect(conns.open()).toBe(1);

  await page.getByTestId('inc').click();
  await expect(page.getByTestId('count')).toHaveText('1');
  expect(errors(), 'console').toEqual([]);
});

// There is one connection per (component-id, user), not per tab, so
// a second page of the same user takes the connection over. The first page's
// stream used to stay open — unregistered, so with no pushes and no heartbeat —
// until the server's idle timeout.
test('live counter: a stream taken over by another page of the same user is closed', async ({ browser }) => {
  const first = await (await browser.newContext()).newPage();
  const second = await (await browser.newContext()).newPage();
  const firstConns = trackConnections(first);
  const secondConns = trackConnections(second);

  await first.goto('/ds/nds/home.home/home/init?example=live-counter&user=frank');
  await expect(first.getByTestId('count')).toHaveText('0');
  await second.goto('/ds/nds/home.home/home/init?example=live-counter&user=frank');
  await expect(second.getByTestId('count')).toHaveText('0');

  await first.waitForTimeout(1_000);
  console.log(`taken over: the first page has ${firstConns.open()} open, the second ${secondConns.open()}`);
  await expect.poll(() => firstConns.open(), { timeout: 3_000 }).toBe(0);
  expect(secondConns.open()).toBe(1);

  await first.context().close();
  await second.context().close();
});

// The same, on one element: Datastar 1.0 cancels a request only when one with the
// same method and URL starts (RC8: any request on the same element). A
// connection re-opened from the same element with a different URL — a changed
// query param, like a session id — left the old stream open on the client, and
// unregistered on the server.
test('live counter: a connection re-opened with a different URL leaves one stream open', async ({ page }) => {
  const errors = collectConsoleErrors(page);
  const conns = trackConnections(page);

  await page.goto('/ds/nds/home.home/home/init?example=live-counter&user=grace');
  await expect(page.getByTestId('count')).toHaveText('0');

  // the same connection, with one more query param
  await page.locator('#live1-mount').evaluate((el) => {
    const expr = el.getAttribute('data-on:ds-reconnect')!;
    el.setAttribute('data-on:ds-reconnect', expr.replace(/\)$/, "+'&probe=1')"));
  });
  await page.locator('#live1-mount').dispatchEvent('ds-reconnect');
  await expect.poll(() => conns.opened()).toBe(2);

  await page.waitForTimeout(1_000);
  console.log(`re-opened with another URL: ${conns.opened()} opened, ${conns.open()} open`);
  expect(conns.open()).toBe(1);

  await page.getByTestId('inc').click();
  await expect(page.getByTestId('count')).toHaveText('1');
  expect(errors(), 'console').toEqual([]);
});

// Closing the taken-over stream ends the first page's
// fetch, and its watchdog reconnects — taking the connection back, so the
// second page's watchdog reconnects… The two pages must not fight: the page
// that was taken over waits for the user's attention.
test('live counter: two pages of the same user do not take the connection from each other', async ({ browser }) => {
  const first = await (await browser.newContext()).newPage();
  const second = await (await browser.newContext()).newPage();
  const firstConns = trackConnections(first);
  const secondConns = trackConnections(second);

  await first.goto('/ds/nds/home.home/home/init?example=live-counter&user=helen');
  await expect(first.getByTestId('count')).toHaveText('0');
  await second.goto('/ds/nds/home.home/home/init?example=live-counter&user=helen');
  await expect(second.getByTestId('count')).toHaveText('0');

  // three watchdog periods
  await second.waitForTimeout(6_500);
  console.log(`two pages, same user: first opened ${firstConns.opened()} (${firstConns.open()} open), second opened ${secondConns.opened()} (${secondConns.open()} open)`);
  expect(firstConns.opened()).toBe(1);
  expect(firstConns.open()).toBe(0);
  expect(secondConns.opened()).toBe(1);
  expect(secondConns.open()).toBe(1);

  await first.context().close();
  await second.context().close();
});

// …and the page the user comes back to takes the connection back.
test('live counter: the taken-over page takes the connection back on focus', async ({ browser }) => {
  const first = await (await browser.newContext()).newPage();
  const second = await (await browser.newContext()).newPage();
  const firstErrors = collectConsoleErrors(first);
  const firstConns = trackConnections(first);
  const secondConns = trackConnections(second);

  await first.goto('/ds/nds/home.home/home/init?example=live-counter&user=ivan');
  await expect(first.getByTestId('count')).toHaveText('0');
  await second.goto('/ds/nds/home.home/home/init?example=live-counter&user=ivan');
  await expect(second.getByTestId('count')).toHaveText('0');
  await expect.poll(() => firstConns.open()).toBe(0);

  await first.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect.poll(() => firstConns.open()).toBe(1);
  await expect.poll(() => secondConns.open()).toBe(0);

  // the second page is the dormant one now: it stays quiet
  await second.waitForTimeout(4_500);
  console.log(`after focus: first opened ${firstConns.opened()} (${firstConns.open()} open), second opened ${secondConns.opened()} (${secondConns.open()} open)`);
  expect(firstConns.opened()).toBe(2);
  expect(secondConns.opened()).toBe(1);

  await first.getByTestId('inc').click();
  await expect(first.getByTestId('count')).toHaveText('1');
  expect(firstErrors(), 'console').toEqual([]);
  await first.context().close();
  await second.context().close();
});
