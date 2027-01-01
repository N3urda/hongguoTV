// SPDX-License-Identifier: GPL-3.0-only
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { test } from "node:test";
import { setImmediate } from "node:timers/promises";

const source = name => readFile(new URL("../ui/" + name, import.meta.url), "utf8");
const moduleUrl = text => "data:text/javascript;base64," + Buffer.from(text).toString("base64");
const { settingsPage } = await import(moduleUrl((await source("settings.js"))
  .replace("./danmaku.js", moduleUrl(await source("danmaku.js")))));

function node(tag, className, textContent) {
  return {
    tag, className, textContent, children: [],
    append(...items) { this.children.push(...items); },
    replaceChildren(...items) { this.children = items; },
    setAttribute() {},
    addEventListener(type, action) { this[type] = action; },
    querySelectorAll(tags) {
      return this.children.flatMap(child => [
        ...(tags.split(", ").includes(child.tag) ? [child] : []),
        ...(child.querySelectorAll?.(tags) ?? []),
      ]);
    },
  };
}

test("failed storage returns to QR login, keeps remember selected and stops polling", async t => {
  const scope = new AbortController();
  const timers = new Map();
  const originals = { document: globalThis.document, setTimeout, clearTimeout };
  t.after(() => {
    scope.abort();
    Object.assign(globalThis, originals);
  });
  globalThis.document = { createElement: node, createTextNode: text => ({ text }) };
  globalThis.setTimeout = fn => { timers.set(fn, fn); return fn; };
  globalThis.clearTimeout = fn => timers.delete(fn);
  const attempts = [];
  const layout = settingsPage(scope.signal, {
    initialTab: "account", node,
    button: (label, click) => Object.assign(node("button", "", label), { click }),
    post: async (path, body) => {
      assert.equal(path, "api/account/qr");
      attempts.push(body.remember);
      return { challenge: { id: "fixture", remaining: 60 } };
    },
    request: async path => {
      if (path === "api/account") return {};
      assert.equal(path, "api/account/qr/fixture");
      return { notice: "无法确认登录态已保存", profile: null, challenge: null };
    },
  });
  await setImmediate();
  const [, body, notice] = layout.children[1].children;
  await body.querySelectorAll("button")[0].click();
  assert.equal(timers.size, 1);
  const [poll] = timers.keys();
  timers.delete(poll);
  await poll();
  assert.equal(timers.size, 0);
  assert.equal(notice.textContent, "无法确认登录态已保存");
  const [checkbox] = body.querySelectorAll("input");
  assert.equal(checkbox.checked, true);
  checkbox.checked = false;
  checkbox.change();
  await body.querySelectorAll("button")[0].click();
  assert.deepEqual(attempts, [true, false]);
  scope.abort();
  assert.equal(timers.size, 0);
});
