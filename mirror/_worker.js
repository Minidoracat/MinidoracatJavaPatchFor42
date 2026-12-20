// Client 修補包的中國大陸鏡像：Cloudflare Pages 專案 mdc-javapatch（advanced mode），網址 https://mdc-javapatch.pages.dev。
// 只轉發本 repo Releases 的三支一行指令腳本與三種安裝包，路徑形狀和 github.com 相同：玩家的指令把
// https://github.com/Minidoracat/MinidoracatJavaPatchFor42 換成鏡像網域，其餘照舊。白名單以外一律 404、不連上游，不能被當成通用代理。
// 根目錄的說明頁是靜態檔（index.html、404.html），_routes.json 只讓 /releases/* 進這支 worker。
// 404.html 不可刪：沒有它，Pages 對任何找不到的路徑都回 index.html（200），worker 額度用完時腳本網址會拿到 HTML，
// bash -c "$(curl -fsSL …)" 就把網頁當腳本跑。
// 改完跑 node patcher/tests-client-installer/mirror-test.mjs，再由維護者手動部署（部署金鑰不放 GitHub）：
//   npx wrangler pages deploy mirror --project-name mdc-javapatch --branch main
const GH = "https://github.com/Minidoracat/MinidoracatJavaPatchFor42";
const REL = GH + "/releases";
const UA = { "User-Agent": "mdc-javapatch-mirror" };
const V = "\\d{1,4}\\.\\d{1,4}\\.\\d{1,4}";
const SCRIPT = new RegExp(`^/releases/(?:latest/download|download/client-v${V})/install-(?:windows\\.ps1|mac\\.sh|linux\\.sh)$`);
// 安裝包檔名裡的包版本必須等於 tag（遊戲版本不限）
const ASSET = new RegExp(`^/releases/download/client-v(${V})/MinidoracatClientPatches-${V}-\\1(?:\\.zip|-macOS\\.zip|-Linux\\.tar\\.gz)$`);
// 三支腳本（0.3.3 起每一版）的最後一行固定是這兩種：拿它判斷上游給的腳本完整，截斷的不送。build-client.ps1 擋模板改掉它
const END = { ps1: "} @args", sh: 'main "$@"' };

const text = (status, body) => new Response(body, {
  status, headers: { "Content-Type": "text/plain; charset=utf-8", "X-Content-Type-Options": "nosniff" },
});
// 上游的錯誤頁不帶出來
const upstreamError = (status) => text(status === 404 ? 404 : 502, "upstream " + status);

// 安裝包原樣串流，SHA-256 由腳本自己比對。不快取：同一個 tag 的附件重建時會整組覆蓋
async function relay(path, method) {
  let up;
  try { up = await fetch(GH + path, { method, headers: UA, cache: "no-store" }); } catch { return text(502, "upstream unreachable"); }
  if (up.status !== 200) return upstreamError(up.status);
  const res = new Response(up.body, up);
  res.headers.delete("Set-Cookie");
  res.headers.delete("Accept-Ranges"); // 不處理 Range，別讓分段下載工具以為可以續傳
  res.headers.set("Cache-Control", "no-store");
  res.headers.set("X-Content-Type-Options", "nosniff");
  return res;
}

// 每次取上游的完整腳本，把每一處 GitHub 的 Releases 網址換成送出這份腳本的網域：下載安裝包、Linux 印出的 Mac 指令都走鏡像
async function script(path, hostname, method) {
  // 網域會寫進被執行的腳本：只收一般主機名，固定 https、不帶埠號
  if (!/^[a-z0-9.-]+$/.test(hostname)) return text(400, "Bad Host");
  let body;
  try {
    const up = await fetch(GH + path, { headers: UA, cache: "no-store" }); // HEAD 也取全文：確認改得了才回 200
    if (up.status !== 200) return upstreamError(up.status);
    body = await up.text();
  } catch { return text(502, "upstream unreachable"); }
  const parts = body.split(REL);
  // 沒有 Releases 網址（上游給的不是安裝腳本，或模板改了）或最後一行不對（截斷）就不送
  if (parts.length < 2 || !body.trimEnd().endsWith(END[path.slice(path.lastIndexOf(".") + 1)])) return text(502, "not an installer");
  return new Response(method === "HEAD" ? null : parts.join(`https://${hostname}/releases`), {
    headers: { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" },
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    // _routes.json 沒擋下的非 /releases/ 請求交回靜態檔
    if (!url.pathname.startsWith("/releases/")) return env.ASSETS.fetch(request);
    if (request.method !== "GET" && request.method !== "HEAD") {
      return new Response("Method Not Allowed", { status: 405, headers: { Allow: "GET, HEAD" } });
    }
    if (SCRIPT.test(url.pathname)) return script(url.pathname, url.hostname, request.method);
    if (ASSET.test(url.pathname)) return relay(url.pathname, request.method);
    return text(404, "Not Found");
  },
};
