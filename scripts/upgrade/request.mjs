// HTTP requests of the upgrade test, each with a limit.

const LIMIT_MS = 10_000;

/**
 * Sends a request and reads the whole answer, or rejects after `limit` milliseconds. The timer does
 * more than bound the wait: a fetch cut off while a bot opens its port can stay pending with
 * nothing left on the event loop, and Node then ends the test with exit code 13.
 */
export async function request(url, options = {}, limit = LIMIT_MS) {
  const controller = new AbortController();
  let timer;
  const expired = new Promise((_, reject) => {
    timer = setTimeout(() => {
      reject(new Error(`${options.method ?? 'GET'} ${new URL(url).pathname} had no answer in ${limit} ms`));
      controller.abort();
    }, limit);
  });
  const answered = async () => {
    const response = await fetch(url, { ...options, signal: controller.signal });
    return { status: response.status, headers: response.headers, body: await response.text() };
  };
  try {
    return await Promise.race([answered(), expired]);
  } finally {
    clearTimeout(timer);
  }
}
