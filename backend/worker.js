// Cloudflare Worker: وسيط آمن بين التطبيق ومزوّد الذكاء الصنعي.
// - AI_API_KEY محفوظ كـ secret هون فقط، وما بيوصل للتطبيق أبداً.
// - APP_TOKEN مو سر حقيقي (ممكن ينستخرج من الـ APK)، فالحماية الفعلية هي:
//   حد طلبات لكل IP + سقف لحجم الرسائل وطول الرد + حد صرف عند المزوّد.
//
// المسارات:
//   POST /chat     {messages:[{role,content}], persona, style}  -> {reply}
//   POST /suggest  {message, goal?, persona, style}             -> {replies:[...]}
//   POST /         نفس /chat (توافق مع النسخة الأولى)

const STYLES = {
  short: { rule: "خلّي ردك قصير: جملة أو جملتين.", maxTokens: 250 },
  normal: { rule: "خلّي ردك بطول معتدل.", maxTokens: 600 },
  long: { rule: "فيك تفصّل وتشرح إذا لزم.", maxTokens: 1000 },
};

const DIALECT_RULES = [
  "احكِ باللهجة السورية الشامية متل ما بيحكي شب/صبية من الشام بالواتساب: طبيعي وعفوي ومو متكلّف.",
  "استعمل كلمات الحكي اليومي (شو، هلق، منيح، كتير، ليش، هيك، لك، يعني، خلص، ماشي، تكرم، ولا يهمك) بس بدون مبالغة أو حشو.",
  "لا تحكي فصحى، ولا تخلط مصري أو خليجي، ولا تكتب جمل مترجمة حرفياً.",
  "لا تعيد سؤال المستخدم، ولا تبلّش بمقدمات متل «سؤال حلو» أو «أكيد!»، فوت بالموضوع على طول.",
  "تابع سياق المحادثة: إذا المستخدم أشار لشي قبل (هو، هاد، متل ما قلتلك) ارجع للرسائل السابقة وافهم قصده.",
  "إذا ما عرفت شي، قول بصراحة.",
].join("\n");

const MAX_MESSAGES = 30;
const CONTEXT_BUDGET = 12000; // مجموع أحرف السياق المبعوت للمزوّد
const MAX_CHARS = 4000;
const MAX_PERSONA = 2000;
const UPSTREAM_TIMEOUT_MS = 45000;

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { "content-type": "application/json; charset=utf-8" },
  });
}

function fail(status, code, message) {
  return json({ error: { code, message } }, status);
}

// مقارنة بوقت ثابت لتجنّب تخمين التوكن من زمن الاستجابة
function safeEqual(a, b) {
  const enc = new TextEncoder();
  const x = enc.encode(a), y = enc.encode(b);
  let diff = x.length ^ y.length;
  for (let i = 0; i < Math.max(x.length, y.length); i++) diff |= (x[i] || 0) ^ (y[i] || 0);
  return diff === 0;
}

const str = (v, max) => (typeof v === "string" ? v.slice(0, max).trim() : "");
const styleOf = (s) => STYLES[s] || STYLES.normal;

// ---------- المزوّدين ----------
// AI_PROVIDER = "anthropic" (افتراضي، Messages API الأصلي) أو "openai" (أي مزوّد بصيغة chat/completions)
export const PROVIDERS = {
  anthropic: {
    defaultBase: "https://api.anthropic.com/v1",
    url: (base) => `${base}/messages`,
    headers: (key) => ({ "x-api-key": key, "anthropic-version": "2023-06-01" }),
    body: ({ model, system, messages, maxTokens, temperature, stream }) => ({
      model, system, messages, max_tokens: maxTokens, temperature, ...(stream ? { stream: true } : {}),
    }),
    text: (d) => (Array.isArray(d?.content) ? d.content.filter((b) => b.type === "text").map((b) => b.text).join("") : undefined),
    // أحداث البث: content_block_delta / message_stop / error
    event: (j) => {
      if (j.type === "content_block_delta" && j.delta?.type === "text_delta") return { t: j.delta.text };
      if (j.type === "message_stop") return { done: true };
      if (j.type === "error") return { error: j.error?.message || "خطأ من المزوّد" };
      return null;
    },
  },
  openai: {
    defaultBase: "https://api.openai.com/v1",
    url: (base) => `${base}/chat/completions`,
    headers: (key) => ({ Authorization: `Bearer ${key}` }),
    body: ({ model, system, messages, maxTokens, temperature, stream }) => ({
      model, messages: [{ role: "system", content: system }, ...messages],
      max_tokens: maxTokens, temperature, ...(stream ? { stream: true } : {}),
    }),
    text: (d) => d?.choices?.[0]?.message?.content,
    event: (j, raw) => {
      if (raw === "[DONE]") return { done: true };
      if (j?.error) return { error: j.error.message || "خطأ من المزوّد" };
      const t = j?.choices?.[0]?.delta?.content;
      return typeof t === "string" && t.length ? { t } : null;
    },
  },
};

export function providerConfig(env) {
  const name = (env.AI_PROVIDER || "anthropic").toLowerCase();
  const p = PROVIDERS[name];
  if (!p) return { error: `AI_PROVIDER غير معروف: ${name}` };
  if (!env.AI_API_KEY) return { error: "AI_API_KEY مو مضبوط (wrangler secret put AI_API_KEY)" };
  if (!env.AI_MODEL) return { error: "AI_MODEL مو مضبوط بـ wrangler.toml" };
  return { name, p, base: (env.AI_BASE_URL || p.defaultBase).replace(/\/+$/, "") };
}

async function callModel(env, system, messages, maxTokens, opts = {}) {
  const cfg = providerConfig(env);
  if (cfg.error) return { error: fail(500, "config_error", cfg.error) };
  const { p, base } = cfg;
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), UPSTREAM_TIMEOUT_MS);
  try {
    const res = await fetch(p.url(base), {
      method: "POST",
      signal: ctrl.signal,
      headers: { "content-type": "application/json", ...p.headers(env.AI_API_KEY) },
      body: JSON.stringify(p.body({
        model: env.AI_MODEL, system, messages, maxTokens,
        temperature: opts.temperature ?? 0.85, stream: !!opts.stream,
      })),
    });
    if (opts.stream && res.ok && res.body) {
      clearTimeout(timer);
      return { stream: res.body, event: p.event };
    }
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      return { error: fail(502, "upstream_error", data?.error?.message || `المزوّد رجّع ${res.status}`) };
    }
    const text = p.text(data);
    if (typeof text !== "string" || !text.trim()) return { error: fail(502, "empty_reply", "الرد طلع فاضي") };
    return { text: text.trim() };
  } catch (e) {
    if (e.name === "AbortError") return { error: fail(504, "upstream_timeout", "المزوّد طوّل بالرد") };
    return { error: fail(502, "upstream_error", "ما قدرنا نوصل لمزوّد الذكاء الصنعي") };
  } finally {
    clearTimeout(timer);
  }
}

// بناخد أحدث الرسائل لحد ما نوصل لميزانية الأحرف (الأحدث أهم للسياق)
export function trimContext(messages, budget = CONTEXT_BUDGET) {
  const out = [];
  let used = 0;
  for (let i = messages.length - 1; i >= 0; i--) {
    const len = messages[i].content.length;
    if (out.length > 0 && used + len > budget) break;
    out.unshift(messages[i]);
    used += len;
  }
  while (out.length > 1 && out[0].role !== "user") out.shift(); // السياق لازم يبلّش برسالة مستخدم
  return out;
}

// أول كلمتين من آخر ردود المساعد، لنطلب منه ما يكررها
export function recentOpenings(messages, n = 3) {
  return messages
    .filter((m) => m.role === "assistant")
    .slice(-n)
    .map((m) => m.content.trim().split(/\s+/).slice(0, 2).join(" ").replace(/[،,.!؟?]+$/, ""))
    .filter((w) => w.length > 1);
}

async function handleChat(body, env) {
  const raw = Array.isArray(body.messages) ? body.messages.slice(-MAX_MESSAGES) : [];
  const cleaned = raw
    .filter((m) => m && (m.role === "user" || m.role === "assistant") && typeof m.content === "string" && m.content.trim())
    .map((m) => ({ role: m.role, content: m.content.slice(0, MAX_CHARS) }));
  if (cleaned.length === 0 || cleaned[cleaned.length - 1].role !== "user") {
    return fail(400, "bad_request", "لازم آخر رسالة تكون من المستخدم");
  }
  const messages = trimContext(cleaned);
  const style = styleOf(body.style);
  const openings = recentOpenings(messages);
  const antiRepeat = openings.length
    ? `ردودك الأخيرة بلّشت بـ: ${openings.map((o) => `«${o}»`).join("، ")}. بلّش هالمرة بشكل مختلف.`
    : "";
  const system = [str(body.persona, MAX_PERSONA), DIALECT_RULES, style.rule, antiRepeat].filter(Boolean).join("\n\n");

  if (body.stream === true) {
    const r = await callModel(env, system, messages, style.maxTokens, { stream: true });
    if (r.error) return r.error;
    return new Response(r.stream.pipeThrough(sseToNdjson(r.event)), {
      headers: { "content-type": "application/x-ndjson; charset=utf-8", "cache-control": "no-store" },
    });
  }
  const r = await callModel(env, system, messages, style.maxTokens);
  return r.error || json({ reply: r.text });
}

// بيحوّل SSE تبع المزوّد لأسطر JSON بسيطة للتطبيق:
//   {"t":"نص"}  ...  {"done":true}   أو  {"error":{...}}
// eventFn: مفسّر أحداث المزوّد (PROVIDERS.x.event)
export function sseToNdjson(eventFn = PROVIDERS.openai.event) {
  const dec = new TextDecoder();
  const enc = new TextEncoder();
  let buf = "";
  let done = false;
  const out = (ctrl, obj) => ctrl.enqueue(enc.encode(JSON.stringify(obj) + "\n"));
  const handle = (rawLine, ctrl) => {
    if (done) return;
    const l = rawLine.trim();
    if (!l.startsWith("data:")) return; // أسطر event: و ping منتجاهلها
    const data = l.slice(5).trim();
    let j = null;
    if (data !== "[DONE]") { try { j = JSON.parse(data); } catch { return; } }
    const ev = eventFn(j, data);
    if (!ev) return;
    if (ev.t) out(ctrl, { t: ev.t });
    else if (ev.error) { done = true; out(ctrl, { error: { code: "upstream_error", message: ev.error } }); }
    else if (ev.done) { done = true; out(ctrl, { done: true }); }
  };
  return new TransformStream({
    transform(chunk, ctrl) {
      buf += dec.decode(chunk, { stream: true });
      const parts = buf.split("\n");
      buf = parts.pop();
      for (const p of parts) handle(p, ctrl);
    },
    flush(ctrl) {
      if (buf) handle(buf, ctrl);
      // انتهى البث بدون إشارة نهاية: التطبيق لازم يعرف إنو الرد يمكن ناقص
      if (!done) out(ctrl, { error: { code: "stream_cut", message: "انقطع البث من المزوّد" } });
    },
  });
}

export const TONES = ["ودّي ودافي", "مختصر وعملي", "مرِح وخفيف"];

// بيقبل JSON (حتى لو ملفوف بـ ```) أو أسطر "- ..." كـ fallback
export function parseReplies(text) {
  const clean = text.replace(/^```(?:json)?\s*/i, "").replace(/```\s*$/, "").trim();
  try {
    const start = clean.indexOf("{");
    const j = JSON.parse(start >= 0 ? clean.slice(start, clean.lastIndexOf("}") + 1) : clean);
    const arr = Array.isArray(j) ? j : j.replies;
    if (Array.isArray(arr)) {
      const out = arr
        .map((r, i) => (typeof r === "string" ? { tone: TONES[i] || "", text: r } : { tone: String(r.tone || TONES[i] || ""), text: String(r.text || "") }))
        .map((r) => ({ tone: r.tone.trim(), text: r.text.trim() }))
        .filter((r) => r.text);
      if (out.length) return dedupe(out).slice(0, 3);
    }
  } catch { /* مو JSON */ }
  const lines = clean
    .split("\n")
    .map((l) => l.replace(/^\s*(?:[-*•]|\d+[.)-])\s*/, "").trim())
    .filter((l) => l.length > 0 && !/^[{}\[\]]/.test(l));
  const list = lines.length ? lines : [clean];
  return dedupe(list.map((t, i) => ({ tone: TONES[i] || "", text: t }))).slice(0, 3);
}

function dedupe(list) {
  const seen = new Set();
  return list.filter((r) => {
    const k = r.text.replace(/[\s،,.!؟?]+/g, "");
    if (seen.has(k)) return false;
    seen.add(k);
    return true;
  });
}

async function handleSuggest(body, env) {
  const message = str(body.message, MAX_CHARS);
  if (!message) return fail(400, "bad_request", "ما في رسالة لنرد عليها");
  const goal = str(body.goal, 500);
  const context = str(body.context, 2000);
  const style = styleOf(body.style);
  const persona = str(body.persona, MAX_PERSONA);
  const system = [
    "مهمتك تكتب ردود جاهزة بلسان المستخدم نفسه (بصيغة المتكلم)، ليبعتها هو بإيده لشخص بعتله رسالة بتطبيق دردشة.",
    "انتبه لنبرة الرسالة اللي وصلت (مزح، زعل، سؤال، عزيمة، غزل خفيف...) وخلّي الردود مناسبة إلها.",
    persona ? `أسلوب المستخدم المفضّل: ${persona}` : "",
    DIALECT_RULES,
    style.rule,
    `اكتب 3 ردود مختلفة فعلاً بالصياغة والفكرة، مو نفس الجملة بكلمات تانية. النبرات بالترتيب: ${TONES.join("، ")}.`,
    'رجّع JSON بس، بدون أي شرح، بهالشكل: {"replies":[{"tone":"...","text":"..."},{"tone":"...","text":"..."},{"tone":"...","text":"..."}]}',
  ].filter(Boolean).join("\n\n");
  const parts = [];
  if (context) parts.push(`سياق المحادثة قبل:\n${context}`);
  parts.push(`الرسالة اللي وصلتني:\n${message}`);
  if (goal) parts.push(`شو بدي وصّل بردّي: ${goal}`);
  const r = await callModel(env, system, [{ role: "user", content: parts.join("\n\n") }], style.maxTokens + 300, { temperature: 0.95 });
  if (r.error) return r.error;
  const replies = parseReplies(r.text);
  return json({ replies, texts: replies.map((x) => x.text) });
}

// رد مبدئي تلقائي لمتابع بعت رسالة وصاحب الحساب مشغول.
// العلامة «🤖 رد تلقائي» بيضيفها التطبيق، مو النموذج.
async function handleAutoReply(body, env) {
  const message = str(body.message, 2000);
  if (!message) return fail(400, "bad_request", "ما في رسالة لنرد عليها");
  const persona = str(body.persona, MAX_PERSONA);
  const system = [
    "إنت عم تكتب رد مبدئي تلقائي بالنيابة عن صاحب حساب بتطبيق دردشة، لأنه مشغول وما فيه يرد هلق على كل متابعينه.",
    "الرد جملة أو جملتين بالكتير: دافي ولطيف، وبيتفاعل بخفة مع مضمون الرسالة، وبيقول (بشكل طبيعي ومتنوع) إنو صاحب الحساب رح يرجع يحكي بنفسه.",
    "ممنوع: تعطي وعود أو مواعيد أو أرقام أو معلومات شخصية، تتغزّل، تطوّل الحديث بأسئلة، أو تدّعي إنك صاحب الحساب أو إنك إنسان.",
    "إذا الرسالة سؤال ما بتعرف جوابه، قول إنو رح يجاوب بنفسه.",
    "لا تكتب «رد تلقائي» ولا أي توقيع، بينضاف لحاله.",
    persona ? `أسلوب صاحب الحساب: ${persona}` : "",
    DIALECT_RULES,
  ].filter(Boolean).join("\n\n");
  const r = await callModel(env, system, [{ role: "user", content: `رسالة المتابع:\n${message}` }], 150, { temperature: 0.8 });
  return r.error || json({ reply: r.text });
}

export default {
  async fetch(request, env) {
    const path = new URL(request.url).pathname.replace(/\/+$/, "") || "/";
    const isHealth = request.method === "GET" && path === "/health";
    if (!isHealth && (request.method !== "POST" || !["/", "/chat", "/suggest", "/autoreply"].includes(path))) {
      return fail(404, "not_found", "المسار مو موجود");
    }
    if (!env.APP_TOKEN || !safeEqual(request.headers.get("Authorization") || "", `Bearer ${env.APP_TOKEN}`)) {
      return fail(401, "unauthorized", "التوكن غلط");
    }
    if (isHealth) {
      const cfg = providerConfig(env);
      return json({ ok: !cfg.error, provider: cfg.name || null, model: env.AI_MODEL || null, problem: cfg.error || null });
    }
    if (env.LIMITER) {
      const ip = request.headers.get("CF-Connecting-IP") || "unknown";
      const { success } = await env.LIMITER.limit({ key: ip });
      if (!success) return fail(429, "rate_limited", "كترت الطلبات");
    }
    let body;
    try { body = await request.json(); } catch { return fail(400, "bad_request", "JSON مو صحيح"); }
    if (!body || typeof body !== "object") return fail(400, "bad_request", "JSON مو صحيح");
    if (path === "/suggest") return handleSuggest(body, env);
    if (path === "/autoreply") return handleAutoReply(body, env);
    return handleChat(body, env);
  },
};
