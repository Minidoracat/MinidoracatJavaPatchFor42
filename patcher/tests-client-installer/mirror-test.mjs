// mirror/_worker.js 的白名單、腳本改寫與轉發，和說明頁的三條命令：node patcher/tests-client-installer/mirror-test.mjs（Node 18 以上，不需要安裝套件）
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";

const root = new URL("../../", import.meta.url);
// 用 data: 匯入：_worker.js 是 ES module，repo 沒有 package.json 標 "type": "module"
const src = await readFile(new URL("mirror/_worker.js", root), "utf8");
const worker = (await import("data:text/javascript," + encodeURIComponent(src))).default;
// Windows 的 checkout 可能是 CRLF；發布的腳本是 LF（build-client.ps1 會轉）
const lf = async (p) => (await readFile(new URL(p, root), "utf8")).replaceAll("\r\n", "\n");
const templates = {
  "install-windows.ps1": await lf("deploy-client/install-online.ps1"),
  "install-mac.sh": await lf("deploy-client/mac/install-online.sh"),
  "install-linux.sh": await lf("deploy-client/linux/install-online.sh"),
};

const GH = "https://github.com/Minidoracat/MinidoracatJavaPatchFor42";
let calls = [];
let assets = [];
let upstream = () => new Response("body");
globalThis.fetch = async (url, init) => { calls.push([String(url), init]); return upstream(String(url)); };
const env = { ASSETS: { fetch: async (req) => { assets.push(new URL(req.url).pathname); return new Response("static"); } } };
const ask = (path, method = "GET", host = "m.example") => worker.fetch(new Request(`https://${host}${path}`, { method }), env);
const reset = () => { calls = []; assets = []; };

// 白名單以外的 /releases/ 一律 404、不連上游；安裝包檔名的包版本必須等於 tag
for (const p of ["/releases/", "/releases/latest", "/releases/tag/client-v0.3.16", "/releases/latest/download/install-windows.ps1/",
  "/releases/latest/download/install.ps1", "/releases/download/v0.3.16/install-mac.sh", "/releases/download/client-v0.3/install-mac.sh",
  "/releases/latest/download/MinidoracatClientPatches-42.23.0-0.3.16.zip",
  "/releases/download/client-v0.3.16/MinidoracatClientPatches-42.23.0-0.3.15.zip",
  "/releases/download/client-v0.3.16/MinidoracatClientPatches-42.23.0-0.3.16.exe",
  "/releases/download/client-v0.3.16/SHA256SUMS.txt", "/releases/download/client-v0.3.16/install-windows.ps1.bak",
  "/releases/download/client-v0.3.16/%2e%2e/install-mac.sh", "/releases//evil.example/install-mac.sh"]) {
  reset();
  const r = await ask(p);
  assert.equal(r.status, 404, p);
  assert.equal(calls.length + assets.length, 0, p);
}
// /releases/ 以外交回靜態檔（_routes.json 沒生效時的後路），也不連上游
reset();
for (const p of ["/", "/index.html", "/x", "/releases"]) assert.equal(await (await ask(p)).text(), "static", p);
assert.deepEqual(assets, ["/", "/index.html", "/x", "/releases"]);
assert.equal(calls.length, 0);
reset();
assert.equal((await ask("/releases/latest/download/install-mac.sh", "POST")).status, 405);
assert.equal(calls.length, 0);

// 安裝包：對到同路徑的上游，HEAD 照樣用 HEAD；串流原樣轉出，不帶 cookie 與 Accept-Ranges，上下游都不快取
for (const name of ["MinidoracatClientPatches-42.23.0-0.3.16.zip", "MinidoracatClientPatches-42.23.0-0.3.16-macOS.zip",
  "MinidoracatClientPatches-42.23.0-0.3.16-Linux.tar.gz"]) {
  for (const method of ["GET", "HEAD"]) {
    reset();
    upstream = () => new Response(method === "HEAD" ? null : "PK-bytes", {
      headers: { "Content-Type": "application/octet-stream", "Set-Cookie": "a=b", "Accept-Ranges": "bytes", "Content-Length": "8",
        "Cache-Control": "max-age=3600" },
    });
    const path = `/releases/download/client-v0.3.16/${name}`;
    const r = await ask(path, method);
    assert.equal(r.status, 200);
    assert.deepEqual(calls.map(([u, i]) => [u, i.method, i.cache]), [[GH + path, method, "no-store"]]);
    assert.equal(r.headers.get("Set-Cookie"), null);
    assert.equal(r.headers.get("Accept-Ranges"), null);
    assert.equal(r.headers.get("Cache-Control"), "no-store");
    assert.equal(r.headers.get("Content-Type"), "application/octet-stream");
    if (method === "GET") assert.equal(await r.text(), "PK-bytes");
  }
}

// 腳本：三支真模板裡每一處 GitHub 的 Releases 網址都換成請求的網域，其餘逐字不變；HEAD 也向上游取全文
for (const [name, body] of Object.entries(templates)) {
  const count = body.split(GH + "/releases").length - 1;
  assert.ok(count >= 2, `${name} 至少要有指令說明與下載網址兩處`);
  for (const path of [`/releases/latest/download/${name}`, `/releases/download/client-v0.3.16/${name}`]) {
    for (const method of ["GET", "HEAD"]) {
      reset();
      upstream = () => new Response(body, { headers: { "Set-Cookie": "a=b" } });
      const r = await ask(path, method, "mdc-javapatch.pages.dev");
      assert.equal(r.status, 200);
      assert.deepEqual(calls.map(([u, i]) => [u, i.method, i.cache]), [[GH + path, undefined, "no-store"]]);
      assert.equal(r.headers.get("Cache-Control"), "no-store");
      assert.equal(r.headers.get("Set-Cookie"), null);
      if (method === "HEAD") { assert.equal(r.body, null); continue; }
      const out = await r.text();
      assert.equal(out, body.replaceAll(GH + "/releases", "https://mdc-javapatch.pages.dev/releases"));
      assert.ok(!/github/i.test(out), `${name} 改寫後不能再有 GitHub 網址`);
      assert.equal(out.split("https://mdc-javapatch.pages.dev/releases").length - 1, count);
      if (name.endsWith(".ps1")) assert.ok(!/[^\x00-\x7F]|\r/.test(out), "Windows 腳本要維持純 ASCII、LF");
    }
  }
}
// Linux 腳本印給 Mac 使用者的指令也指向鏡像
reset();
upstream = () => new Response(templates["install-linux.sh"]);
assert.ok((await (await ask("/releases/latest/download/install-linux.sh")).text())
  .includes('curl -fsSL https://m.example/releases/latest/download/install-mac.sh'));

// 網域不是一般主機名就不送（它會寫進被執行的腳本），也不連上游
for (const host of ["$(id).example", "a`id`b.example", "a_b.example"]) {
  reset();
  assert.equal((await ask("/releases/latest/download/install-mac.sh", "GET", host)).status, 400, host);
  assert.equal(calls.length, 0);
}
// 上游給的不是完整的安裝腳本就 502、什麼都不送：沒有 Releases 網址、只到檔頭註解、少了最後一行、206、帶 Releases 連結的網頁
for (const [name, body] of Object.entries(templates)) {
  const header = body.slice(0, body.indexOf("\n", body.indexOf(GH + "/releases")) + 1);
  const cut = body.trimEnd().slice(0, body.trimEnd().lastIndexOf("\n") + 1);
  for (const [why, res] of [["no url", () => new Response("<html>login</html>")], ["header only", () => new Response(header)],
    ["no last line", () => new Response(cut)], ["206", () => new Response(body, { status: 206 })],
    ["html", () => new Response(`<html><a href="${GH}/releases/latest">latest</a></html>`)]]) {
    for (const method of ["GET", "HEAD"]) {
      upstream = res;
      const r = await ask(`/releases/latest/download/${name}`, method);
      assert.equal(r.status, 502, `${name} ${why} ${method}`);
      assert.match(await r.text(), /^(not an installer|upstream 206)$/, `${name} ${why} ${method}`);
    }
  }
}
// 連不上上游、或讀到一半斷線：回 502，不拋例外
const broken = () => new Response(new ReadableStream({ start(c) { c.error(new Error("reset")); } }));
for (const [path, res] of [["/releases/latest/download/install-mac.sh", () => { throw new TypeError("fetch failed"); }],
  ["/releases/latest/download/install-mac.sh", broken],
  ["/releases/download/client-v0.3.16/MinidoracatClientPatches-42.23.0-0.3.16.zip", () => { throw new TypeError("fetch failed"); }]]) {
  upstream = res;
  assert.equal((await ask(path)).status, 502, path);
}
// 上游 404 照回 404，其他錯誤回 502，上游的內容與 cookie 都不帶出來
for (const [status, want] of [[404, 404], [429, 502], [500, 502]]) {
  for (const path of ["/releases/latest/download/install-mac.sh", "/releases/download/client-v0.3.16/MinidoracatClientPatches-42.23.0-0.3.16.zip"]) {
    upstream = () => new Response("<html>github</html>", { status, headers: { "Set-Cookie": "a=b" } });
    const r = await ask(path);
    assert.equal(r.status, want, `${status} ${path}`);
    assert.equal(r.headers.get("Set-Cookie"), null);
    assert.ok(!(await r.text()).includes("github"));
  }
}

// 說明頁：三條命令逐字寫在原始碼裡（巡檢用字串找，關掉 JavaScript 也要看得到），而且不載入外部資源（大陸網路會卡住整頁）
const page = await lf("mirror/index.html");
const latest = "https://mdc-javapatch.pages.dev/releases/latest/download/";
assert.deepEqual([...page.matchAll(/<code[^>]*>([^<]*)<\/code>/g)].map((m) => m[1]), [
  `irm ${latest}install-windows.ps1 | iex`,
  `/bin/bash -c "$(curl -fsSL ${latest}install-mac.sh)"`,
  `bash -c "$(curl -fsSL ${latest}install-linux.sh)"`,
]);
assert.deepEqual([...page.matchAll(/(?:src|href|srcset|url|@import)\s*[=(]?\s*["']?((?:https?:)?\/\/[^"')\s>]+)/g)].map((m) => m[1]), [GH]);

console.log("ok");
