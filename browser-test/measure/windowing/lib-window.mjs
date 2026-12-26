// The own-gallery plan's G-5b spike (docs/plans/2026-11-19-own-gallery-tiles.md): windowing of a tile list in
// Continuous with a maintained library, TanStack Virtual's framework-free core (@tanstack/virtual-core, MIT), a
// prototype the measuring script (measure/gallery.mjs windowing) injects into the fixture's page. Never served by the
// app. The library windows items of one axis; the justified rows are CSS's (main.css .wlx-tiles), so its items are the
// rows: after each batch the list's rows, as the browser broke them, all but the last (which the next batch may fill),
// move into row elements of their own (each a .wlx-tiles of one line), which the library places in a host before the
// list (absolutely, at their measured offsets) while they are near the window, and removes when they are not. On a
// change of the list's width every tile goes back into the list and the rows are taken again. Each tile is a list item
// with its place in the list (aria-posinset) and the list's size (aria-setsize: the files loaded).
import {
  Virtualizer, observeWindowOffset, observeWindowRect, windowScroll, measureElement,
} from './virtual-core/index.js';

export function start(win, list, options) {
  const doc = win.document;
  const gap = parseFloat(win.getComputedStyle(list).rowGap) || 0;
  const host = doc.createElement('div');
  host.className = 'wlx-spike-vhost';
  host.setAttribute('role', 'list');
  host.style.cssText = 'position: relative;';
  list.parentNode.insertBefore(host, list);
  const style = doc.createElement('style');
  style.textContent = '.wlx-spike-row { position: absolute; top: 0; left: 0; right: 0; }' +
    ' .wlx-spike-row::after { display: none; }';
  doc.head.appendChild(style);
  const rows = []; // { el, h, key }
  let nextKey = 0;
  let width = list.clientWidth;

  const v = new Virtualizer({
    count: 0,
    getScrollElement: () => win,
    estimateSize: (i) => rows[i].h,
    getItemKey: (i) => rows[i].key,
    scrollToFn: windowScroll,
    observeElementRect: observeWindowRect,
    observeElementOffset: observeWindowOffset,
    measureElement,
    overscan: (options && options.overscan) || 4,
    gap,
    scrollMargin: host.getBoundingClientRect().top + win.scrollY,
    onChange: () => schedule(),
  });
  const unmount = v._didMount();
  v._willUpdate();

  // a render per frame at most: measuring a row element reports a change, which must not render again at once
  let queued = false;
  function schedule() {
    if (queued) return;
    queued = true;
    win.requestAnimationFrame(() => { queued = false; render(); });
  }

  function render() {
    const wanted = v.getVirtualItems();
    host.style.height = (rows.length ? v.getTotalSize() + gap : 0) + 'px';
    const keep = new Set(wanted.map((item) => rows[item.index].el));
    Array.from(host.children).forEach((el) => { if (!keep.has(el)) el.remove(); });
    wanted.forEach((item) => {
      const row = rows[item.index];
      row.el.style.transform = `translateY(${item.start - v.options.scrollMargin}px)`;
      row.el.setAttribute('data-index', String(item.index));
      if (row.el.parentNode !== host) host.appendChild(row.el);
      v.measureElement(row.el);
    });
  }

  /** The list's tiles (and the cut's line) in the list, in order. */
  function tail() { return Array.from(list.children); }

  /** The list's complete rows (all but the last) moved into row elements of their own. */
  function takeRows() {
    const kids = tail();
    const groups = [];
    kids.forEach((el) => {
      const r = el.getBoundingClientRect();
      const g = groups[groups.length - 1];
      if (g && Math.abs(r.top - g.top) < 1) g.nodes.push(el);
      else groups.push({ nodes: [el], top: r.top });
    });
    if (groups.length < 2) return;
    for (let i = 0; i < groups.length - 1; i++) {
      const el = doc.createElement('div');
      el.className = 'wlx-tiles wlx-spike-row';
      groups[i].nodes.forEach((n) => el.appendChild(n));
      rows.push({ el, h: groups[i + 1].top - groups[i].top - gap, key: nextKey++ });
    }
    number();
    v.setOptions({ ...v.options, count: rows.length, scrollMargin: host.getBoundingClientRect().top + win.scrollY });
    v._willUpdate();
    v.measure();
    render();
  }

  function allItems() {
    const out = [];
    rows.forEach((r) => out.push(...r.el.children));
    out.push(...tail());
    return out;
  }

  function number() {
    const all = allItems();
    all.forEach((el, i) => {
      el.setAttribute('role', 'listitem');
      el.setAttribute('aria-posinset', String(i + 1));
      el.setAttribute('aria-setsize', String(all.length));
    });
  }

  /** Every tile back in the list, in order, and the rows taken again (another width breaks them anew). */
  function retake() {
    const frag = doc.createDocumentFragment();
    rows.forEach((r) => { Array.from(r.el.children).forEach((n) => frag.appendChild(n)); r.el.remove(); });
    rows.length = 0;
    list.insertBefore(frag, list.firstChild);
    v.setOptions({ ...v.options, count: 0 });
    v.measure();
    host.style.height = '0px';
    takeRows();
  }

  let pending = false;
  new win.MutationObserver(() => {
    if (pending) return;
    pending = true;
    win.requestAnimationFrame(() => { pending = false; takeRows(); });
  }).observe(list, { childList: true });
  win.addEventListener('resize', () => {
    if (list.clientWidth === width) return;
    width = list.clientWidth;
    retake();
  });
  takeRows();

  return {
    count: () => allItems().length,
    node: (id) => allItems().find((n) => n.getAttribute('data-page-id') === id) || null,
    ids: () => allItems().filter((n) => n.hasAttribute('data-page-id')).map((n) => n.getAttribute('data-page-id')),
    unmount,
  };
}
