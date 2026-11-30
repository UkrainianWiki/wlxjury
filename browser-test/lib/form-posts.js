// A form's POSTs captured by a test, its fields read portably (testing §6): the round form is
// multipart/form-data since R6a (#258, its CSV file field), and a body's text is not URL-encoded then.

/** The fields of a `multipart/form-data` body (`buffer`, its `boundary`): each part without a file as
  * name and value (UTF-8), in order; file parts left out. */
export function multipartFields(buffer, boundary) {
  const fields = new URLSearchParams();
  // one byte a character, so the parts are cut where the bytes are; their values decoded as UTF-8 after
  const text = buffer.toString('latin1');
  for (const part of text.split(`--${boundary}`)) {
    const end = part.indexOf('\r\n\r\n');
    if (end < 0) continue;
    const headers = part.slice(0, end);
    const name = /content-disposition:[^\r\n]*\bname="([^"]*)"/i.exec(headers);
    if (!name || /\bfilename=/i.test(headers)) continue;
    // the value, up to the CRLF before the next boundary
    const value = part.slice(end + 4).replace(/\r\n$/, '');
    fields.append(Buffer.from(name[1], 'latin1').toString('utf8'), Buffer.from(value, 'latin1').toString('utf8'));
  }
  return fields;
}

/** A request's form fields: URL-encoded or multipart, as the engine gives the body; null if it gives none. */
export function requestFields(request) {
  const type = request.headers()['content-type'] || '';
  const boundary = /^multipart\/form-data;.*\bboundary=(?:"([^"]+)"|([^;\s]+))/i.exec(type);
  if (!boundary) return new URLSearchParams(request.postData() || '');
  const buffer = request.postDataBuffer();
  return buffer ? multipartFields(buffer, boundary[1] || boundary[2]) : null;
}

/** The page's form POSTs to `url` (a glob), answered with a blank page (a 204 hangs Chromium's click and is
  * a failed request in WebKit): their fields, as sent. Call before the page loads the form. An engine that
  * gives no multipart body to the route (WebKit with a file field) gets the form's fields as the page read
  * them at its submit (`FormData`, with the submitter), handed over by a binding before the request. */
export async function formPosts(page, url) {
  const sent = [];
  const submitted = [];
  await page.exposeBinding('__wlxFormSubmitted', (_, entries) => { submitted.push(entries); });
  await page.addInitScript(() => {
    document.addEventListener('submit', (event) => {
      if (event.defaultPrevented || !(event.target instanceof HTMLFormElement)) return;
      let data;
      try { data = new FormData(event.target, event.submitter); } catch { data = new FormData(event.target); }
      const entries = [];
      data.forEach((value, key) => { if (typeof value === 'string') entries.push([key, value]); });
      window.__wlxFormSubmitted(entries);
    });
  });
  await page.route(url, async (route) => {
    if (route.request().method() !== 'POST') return route.fallback();
    let fields = requestFields(route.request());
    if (!fields) {
      // the page's binding call left before the request: wait for it briefly
      for (let i = 0; i < 50 && submitted.length === 0; i++) await new Promise((r) => setTimeout(r, 20));
      fields = new URLSearchParams(submitted.shift() || []);
    } else submitted.shift();
    sent.push(fields);
    return route.fulfill({ status: 200, contentType: 'text/html', body: '<!doctype html><title>sent</title>' });
  });
  return sent;
}
