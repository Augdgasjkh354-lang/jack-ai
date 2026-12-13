// Node 22.13+。只请求内存中的 Worker，不连接站点。
import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";

async function site(t) {
  const { default: worker } = await import("../src/worker.js?" + crypto.randomUUID());
  const db = new DatabaseSync(":memory:");
  t.after(() => db.close());
  t.mock.timers.enable({ apis: ["Date"], now: 1800000000000 });
  // 模拟第三版已建表的站点，直接执行 Worker SQL，包括迁移、条件更新、事务和 RETURNING。
  db.exec(`CREATE TABLE owners (id TEXT PRIMARY KEY, key_hash TEXT NOT NULL UNIQUE, name TEXT NOT NULL DEFAULT '',
    admin INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL, last_seen INTEGER NOT NULL DEFAULT 0)`);
  const DB = {
    prepare(sql, args = []) {
      function query() {
        const results = db.prepare(sql).all(...args);
        return { results, meta: db.prepare("SELECT changes() AS changes, last_insert_rowid() AS last_row_id").get() };
      }
      return { bind: (...values) => DB.prepare(sql, values), query, run: async () => query(),
        all: async () => query(), first: async () => db.prepare(sql).get(...args) };
    },
    async batch(statements) {
      db.exec("BEGIN");
      try {
        const result = statements.map((s) => s.query());
        db.exec("COMMIT");
        return result;
      } catch (e) { db.exec("ROLLBACK"); throw e; }
    },
  };
  const auth = { authorization: "Bearer test-device" }, web = {};
  const request = (path, headers, body) => worker.fetch(new Request("https://kavi.invalid/api/" + path, {
    headers, method: body === undefined ? "GET" : "POST", body: JSON.stringify(body),
  }), { DB });
  const api = async (path, body, status = 200, headers = path.startsWith("device/") ? auth : web) => {
    const r = await request(path, headers, body);
    const result = await r.json();
    assert.equal(r.status, status, JSON.stringify(result));
    return result;
  };
  await api("device/claim", {});
  const { token } = await api("device/pair/start", {});
  const paired = await request("pair", {}, { token });
  web.cookie = paired.headers.get("set-cookie").split(";")[0];
  return { api, web, db, state: async () => (await api("state")).device,
    poll: (seq) => api("device/poll?protocol=5&presenceSeq=" + seq) };
}

test("第三版升级后只按手机取件时间判断心跳，旧手机兼容，30 秒严格到期", async (t) => {
  const { api, state, poll } = await site(t);
  assert.ok((await api("device/ping")).features.includes("presenceV1"));
  assert.equal((await state()).status, "never");
  await api("device/poll");
  assert.equal((await state()).online, true);
  t.mock.timers.tick(29999);
  assert.equal((await state()).online, true);
  await api("device/ping");
  t.mock.timers.tick(1);
  assert.equal((await state()).status, "stale");
  assert.equal((await state()).online, false);
  const r = await poll(1);
  assert.ok(r.presenceV1 && r.presenceAccepted);
  assert.deepEqual(await state(), { online: true, status: "standby", onlineMs: 30000, lastSeen: r.now, statusAt: r.now, lastStatus: null });
  t.mock.timers.setTime(r.now - 500);
  assert.equal((await state()).online, false);
  await api("device/presence", { seq: 2, state: "paused" });
  t.mock.timers.setTime(r.now + 100);
  assert.equal((await state()).status, "paused");
  t.mock.timers.tick(30000);
  const history = await state();
  assert.deepEqual([history.status, history.online, history.lastStatus], ["stale", false, "paused"]);
});

test("暂停、受限、退出不续租；迟到和并发重复请求不能领走任务或控制指令", async (t) => {
  const { api, state, poll } = await site(t);
  const active = await api("send", { text: "要停止的任务" });
  const first = await poll(1);
  const { id } = await api("send", { text: "合成消息" });
  const confirm = await api("device/ask", { msg: active.id, title: "测试" });
  await api("confirm", { id: confirm.id, ok: true });
  await api("stop", { id: active.id });
  for (const [seq, status] of [[3, "paused"], [4, "restricted"], [5, "stopped"]]) {
    t.mock.timers.tick(1000);
    assert.ok((await api("device/presence", { seq, state: status })).presenceAccepted);
    assert.deepEqual(await state(), { online: false, status, onlineMs: 30000, lastSeen: first.now, statusAt: Date.now(), lastStatus: status });
  }
  for (const late of [await poll(2), await poll(5), await api("device/poll"), await api("device/presence", { seq: 4, state: "paused" })]) {
    assert.equal(late.presenceAccepted, false);
    assert.equal(late.presenceSeq, 5);
    assert.deepEqual([late.messages, late.answers, late.stops], [[], [], []]);
  }
  assert.equal((await state()).status, "stopped");
  const both = await Promise.all([poll(6), poll(6)]);
  assert.equal(both.filter((r) => r.presenceAccepted).length, 1);
  assert.deepEqual(both.flatMap((r) => r.messages.map((m) => m.id)), [id]);
  assert.deepEqual(both.flatMap((r) => r.answers), [{ id: confirm.id, ok: true }]);
  assert.deepEqual(both.flatMap((r) => r.stops), [active.id]);
  assert.equal((await state()).status, "standby");
});

test("网页凭据不许代报，非法序号和主动报在线不生效，换密钥不继承在线状态", async (t) => {
  const { api, web, state, db, poll } = await site(t);
  await api("device/presence", { seq: 2, state: "paused" }, 401, web);
  await api("device/poll?presenceSeq=2", undefined, 401, web);
  await api("device/presence", { seq: 2, state: "standby" }, 400);
  await api("device/presence", { seq: 0, state: "stopped" }, 400);
  await api("device/poll?presenceSeq=9007199254740992", undefined, 400);
  assert.equal((await state()).status, "never");
  await poll(6);
  await api("device/rekey", { new_key: "replacement" });
  await api("device/presence", { seq: 7, state: "stopped" }, 401);
  const row = db.prepare("SELECT last_seen,presence_seq,presence_at,presence_state,presence_request FROM owners").get();
  assert.deepEqual(Object.values(row), [0, null, null, null, null]);
});
