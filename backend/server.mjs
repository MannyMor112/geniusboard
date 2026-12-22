#!/usr/bin/env node
/**
 * GeniusBoard local LLM backend daemon.
 *
 * Bridges patched Gboard (over http://127.0.0.1:8765) to OpenAI (Codex OAuth / API key),
 * Claude (Claude Code OAuth / CLI / API key), and Gemini (OAuth / API key) accounts.
 */

import http from "node:http";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";

const PORT = Number(process.env.GENIUSBOARD_PORT || 8765);
const HOST = process.env.GENIUSBOARD_HOST || "127.0.0.1";
const STARTED_AT = Date.now();

const DEFAULT_MODELS = {
  openai: process.env.GENIUSBOARD_OPENAI_MODEL || "gpt-6-luna",
  claude: process.env.GENIUSBOARD_CLAUDE_MODEL || "claude-haiku-4-5",
  gemini: process.env.GENIUSBOARD_GEMINI_MODEL || "gemini-2.5-flash-lite",
};

const SUGGESTED_MODELS = {
  openai: ["gpt-6-luna", "gpt-5.6-luna", "gpt-6-sol"],
  claude: ["claude-haiku-4-5", "claude-sonnet-4-6"],
  gemini: ["gemini-2.5-flash-lite", "gemini-2.5-flash"],
};

const SYSTEM_INSTRUCTIONS = `You are an ultra-fast mobile keyboard autocomplete and autocorrect engine.
Given the text immediately before the cursor, return ONLY a compact JSON object with NO markdown fences and NO explanation:
{"autocorrect":null,"completions":["...","...","..."]}

Rules:
1. "completions": array of up to 3 short, natural suggestions (1-3 words max each).
   - If the text ends mid-word (no trailing space), each completion MUST be the full completed word (or word + 1 next word) that replaces the partial last word. Example: "I am going to the stor" -> ["store","store now","storage"].
   - If the text ends with a space, each completion is the next 1-2 words to insert. Example: "See you " -> ["soon","tomorrow","later"].
2. "autocorrect": either null, or {"original":"<exact misspelled word or 2-word phrase at end>","replacement":"<corrected text>"}.
   - Only set "autocorrect" when there is a clear typo or grammar error in the most recently typed word(s) (e.g. "teh" -> "the", "goign" -> "going", "dont" -> "don't").
   - "original" MUST match the exact substring near the end of textBefore (excluding trailing space if any).
   - If the text looks fine or is just an incomplete word being typed, set "autocorrect": null.
3. Preserve the user's language (English, Hebrew, Spanish, etc.) and casing.`;

// Simple LRU cache (key -> { ts, data })
const CACHE_TTL_MS = 60_000;
const CACHE_MAX = 500;
const cache = new Map();

function cacheGet(key) {
  const entry = cache.get(key);
  if (!entry) return null;
  if (Date.now() - entry.ts > CACHE_TTL_MS) {
    cache.delete(key);
    return null;
  }
  // Refresh LRU order
  cache.delete(key);
  cache.set(key, entry);
  return entry.data;
}

function cacheSet(key, data) {
  if (cache.size >= CACHE_MAX) {
    const oldest = cache.keys().next().value;
    if (oldest !== undefined) cache.delete(oldest);
  }
  cache.set(key, { ts: Date.now(), data });
}

function readJsonSafe(filePath) {
  try {
    return JSON.parse(fs.readFileSync(filePath, "utf8"));
  } catch {
    return null;
  }
}

function hasBinary(name) {
  try {
    const res = spawnSync("which", [name], { stdio: "ignore" });
    return res.status === 0;
  } catch {
    return false;
  }
}

function detectProviders() {
  const home = os.homedir();
  const codexAuth = readJsonSafe(path.join(home, ".codex", "auth.json"));
  const claudeAuth = readJsonSafe(path.join(home, ".claude", ".credentials.json"));
  const geminiOAuth = readJsonSafe(path.join(home, ".gemini", "oauth_creds.json"));

  const openaiMode = process.env.OPENAI_API_KEY
    ? "api_key"
    : codexAuth?.tokens?.access_token
      ? "codex_oauth"
      : null;

  const claudeMode = process.env.ANTHROPIC_API_KEY
    ? "api_key"
    : claudeAuth?.claudeAiOauth?.accessToken
      ? "claude_oauth_cli"
      : hasBinary("claude")
        ? "claude_cli"
        : null;

  const geminiMode =
    process.env.GEMINI_API_KEY || process.env.GOOGLE_API_KEY
      ? "api_key"
      : geminiOAuth?.access_token
        ? "gemini_oauth"
        : hasBinary("gemini")
          ? "gemini_cli"
          : null;

  return {
    openai: { configured: Boolean(openaiMode), authMode: openaiMode, defaultModel: DEFAULT_MODELS.openai },
    claude: { configured: Boolean(claudeMode), authMode: claudeMode, defaultModel: DEFAULT_MODELS.claude },
    gemini: { configured: Boolean(geminiMode), authMode: geminiMode, defaultModel: DEFAULT_MODELS.gemini },
  };
}

function pickDefaultProvider(status) {
  const envDefault = process.env.GENIUSBOARD_PROVIDER;
  if (envDefault && status[envDefault]?.configured) return envDefault;
  if (status.openai.configured) return "openai";
  if (status.gemini.configured) return "gemini";
  if (status.claude.configured) return "claude";
  return "openai";
}

function buildUserPrompt({ textBefore, textAfter, currentWord, mode }) {
  const before = (textBefore || "").slice(-240);
  const after = (textAfter || "").slice(0, 60);
  let prompt = `Mode: ${mode || "both"}\nText before cursor: ${JSON.stringify(before)}`;
  if (currentWord) prompt += `\nCurrent partial word: ${JSON.stringify(currentWord)}`;
  if (after) prompt += `\nText after cursor: ${JSON.stringify(after)}`;
  return prompt;
}

function extractJsonObject(raw) {
  if (!raw || typeof raw !== "string") return null;
  let s = raw.trim();
  s = s.replace(/^```(?:json)?\s*/i, "").replace(/\s*```$/i, "").trim();
  const start = s.indexOf("{");
  const end = s.lastIndexOf("}");
  if (start === -1 || end === -1 || end <= start) return null;
  try {
    return JSON.parse(s.slice(start, end + 1));
  } catch {
    return null;
  }
}

function normalizeResult(parsed, maxCompletions = 3) {
  const completions = [];
  if (Array.isArray(parsed?.completions)) {
    for (const item of parsed.completions) {
      if (typeof item === "string") {
        const cleaned = item.trim();
        if (cleaned && !completions.includes(cleaned)) {
          completions.push(cleaned);
        }
      }
      if (completions.length >= maxCompletions) break;
    }
  }

  let autocorrect = null;
  if (
    parsed?.autocorrect &&
    typeof parsed.autocorrect === "object" &&
    typeof parsed.autocorrect.original === "string" &&
    typeof parsed.autocorrect.replacement === "string"
  ) {
    const orig = parsed.autocorrect.original.trim();
    const repl = parsed.autocorrect.replacement.trim();
    if (orig && repl && orig !== repl) {
      autocorrect = { original: orig, replacement: repl };
    }
  }

  return { autocorrect, completions };
}

async function callOpenAI(userPrompt, model, signal) {
  const apiKey = process.env.OPENAI_API_KEY;
  if (apiKey) {
    const res = await fetch("https://api.openai.com/v1/responses", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${apiKey}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        model,
        instructions: SYSTEM_INSTRUCTIONS,
        input: userPrompt,
        reasoning: { effort: "none" },
        max_output_tokens: 96,
        store: false,
      }),
      signal,
    });
    if (!res.ok) {
      const errText = await res.text().catch(() => "");
      throw new Error(`OpenAI API HTTP ${res.status}: ${errText.slice(0, 200)}`);
    }
    const data = await res.json();
    const text =
      data.output_text ||
      data.output?.flatMap((o) => o.content || []).find((c) => c.type === "output_text")?.text ||
      "";
    return text;
  }

  // Codex OAuth login (~/.codex/auth.json)
  const codexAuth = readJsonSafe(path.join(os.homedir(), ".codex", "auth.json"));
  const accessToken = codexAuth?.tokens?.access_token;
  const accountId = codexAuth?.tokens?.account_id;
  if (!accessToken) {
    throw new Error("OpenAI not logged in. Run: geniusboard-cli login openai (or set OPENAI_API_KEY)");
  }

  const headers = {
    Authorization: `Bearer ${accessToken}`,
    "Content-Type": "application/json",
    Accept: "text/event-stream",
  };
  if (accountId) headers["ChatGPT-Account-Id"] = accountId;

  const res = await fetch("https://chatgpt.com/backend-api/codex/responses", {
    method: "POST",
    headers,
    body: JSON.stringify({
      model,
      instructions: SYSTEM_INSTRUCTIONS,
      input: [{ role: "user", content: userPrompt }],
      reasoning: { effort: "none" },
      store: false,
      stream: true,
    }),
    signal,
  });

  if (!res.ok) {
    const errText = await res.text().catch(() => "");
    throw new Error(`Codex OAuth HTTP ${res.status}: ${errText.slice(0, 200)}`);
  }

  const sseText = await res.text();
  let outputText = "";
  for (const line of sseText.split("\n")) {
    if (!line.startsWith("data: ")) continue;
    const payload = line.slice(6).trim();
    if (!payload || payload === "[DONE]") continue;
    try {
      const evt = JSON.parse(payload);
      if (evt.type === "response.output_text.done" && typeof evt.text === "string") {
        outputText = evt.text;
        break;
      }
      if (evt.type === "response.output_text.delta" && typeof evt.delta === "string") {
        outputText += evt.delta;
      }
    } catch {
      // ignore non-JSON SSE lines
    }
  }
  return outputText;
}

async function callClaudeCli(userPrompt, model, timeoutMs = 8000) {
  return new Promise((resolve, reject) => {
    const child = spawn(
      "claude",
      [
        "-p",
        "--model",
        model,
        "--system-prompt",
        SYSTEM_INSTRUCTIONS,
        "--output-format",
        "text",
        userPrompt,
      ],
      { stdio: ["ignore", "pipe", "pipe"] }
    );

    let stdout = "";
    let stderr = "";
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      reject(new Error("claude CLI timed out"));
    }, timeoutMs);

    child.stdout.on("data", (d) => (stdout += d.toString()));
    child.stderr.on("data", (d) => (stderr += d.toString()));
    child.on("error", (err) => {
      clearTimeout(timer);
      reject(err);
    });
    child.on("close", (code) => {
      clearTimeout(timer);
      if (code === 0) resolve(stdout.trim());
      else reject(new Error(`claude CLI exited ${code}: ${stderr.slice(0, 200)}`));
    });
  });
}

async function callClaude(userPrompt, model, signal) {
  const apiKey = process.env.ANTHROPIC_API_KEY;
  if (apiKey) {
    const res = await fetch("https://api.anthropic.com/v1/messages", {
      method: "POST",
      headers: {
        "x-api-key": apiKey,
        "anthropic-version": "2023-06-01",
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        model,
        max_tokens: 96,
        system: SYSTEM_INSTRUCTIONS,
        messages: [{ role: "user", content: userPrompt }],
      }),
      signal,
    });
    if (!res.ok) {
      const errText = await res.text().catch(() => "");
      throw new Error(`Anthropic API HTTP ${res.status}: ${errText.slice(0, 200)}`);
    }
    const data = await res.json();
    return data.content?.find((c) => c.type === "text")?.text || "";
  }

  // Fallback to claude CLI using logged-in agent session
  return callClaudeCli(userPrompt, model);
}

async function callGemini(userPrompt, model, signal) {
  const apiKey = process.env.GEMINI_API_KEY || process.env.GOOGLE_API_KEY;
  const geminiOAuth = readJsonSafe(path.join(os.homedir(), ".gemini", "oauth_creds.json"));
  const accessToken = geminiOAuth?.access_token;

  if (!apiKey && !accessToken) {
    throw new Error("Gemini not configured. Set GEMINI_API_KEY or log in with Gemini CLI.");
  }

  const baseUrl = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(model)}:generateContent`;
  const url = apiKey ? `${baseUrl}?key=${encodeURIComponent(apiKey)}` : baseUrl;
  const headers = { "Content-Type": "application/json" };
  if (!apiKey && accessToken) headers.Authorization = `Bearer ${accessToken}`;

  const res = await fetch(url, {
    method: "POST",
    headers,
    body: JSON.stringify({
      systemInstruction: { parts: [{ text: SYSTEM_INSTRUCTIONS }] },
      contents: [{ role: "user", parts: [{ text: userPrompt }] }],
      generationConfig: {
        temperature: 0.2,
        maxOutputTokens: 96,
        responseMimeType: "application/json",
      },
    }),
    signal,
  });

  if (!res.ok) {
    const errText = await res.text().catch(() => "");
    throw new Error(`Gemini API HTTP ${res.status}: ${errText.slice(0, 200)}`);
  }
  const data = await res.json();
  return data.candidates?.[0]?.content?.parts?.[0]?.text || "";
}

async function handleSuggest(body) {
  const t0 = Date.now();
  const status = detectProviders();
  const provider = (body.provider || pickDefaultProvider(status)).toLowerCase();
  const model = body.model || DEFAULT_MODELS[provider] || DEFAULT_MODELS.openai;
  const maxCompletions = Math.min(Math.max(Number(body.maxCompletions || 3), 1), 5);
  const textBefore = typeof body.textBefore === "string" ? body.textBefore : "";

  if (!textBefore.trim()) {
    return {
      ok: true,
      provider,
      model,
      cached: false,
      latencyMs: Date.now() - t0,
      autocorrect: null,
      completions: [],
    };
  }

  const cacheKey = `${provider}|${model}|${body.mode || "both"}|${textBefore.slice(-160)}`;
  const cached = cacheGet(cacheKey);
  if (cached) {
    return {
      ok: true,
      provider,
      model,
      cached: true,
      latencyMs: Date.now() - t0,
      ...cached,
    };
  }

  const userPrompt = buildUserPrompt(body);
  const controller = new AbortController();
  const timeoutMs = Math.min(Math.max(Number(body.timeoutMs || 5000), 500), 15000);
  const timer = setTimeout(() => controller.abort(), timeoutMs);

  let rawText = "";
  try {
    if (provider === "openai") {
      rawText = await callOpenAI(userPrompt, model, controller.signal);
    } else if (provider === "claude") {
      rawText = await callClaude(userPrompt, model, controller.signal);
    } else if (provider === "gemini") {
      rawText = await callGemini(userPrompt, model, controller.signal);
    } else {
      throw new Error(`Unknown provider: ${provider}`);
    }
  } finally {
    clearTimeout(timer);
  }

  const parsed = extractJsonObject(rawText);
  const normalized = normalizeResult(parsed, maxCompletions);
  cacheSet(cacheKey, normalized);

  return {
    ok: true,
    provider,
    model,
    cached: false,
    latencyMs: Date.now() - t0,
    ...normalized,
  };
}

function sendJson(res, code, obj) {
  const payload = JSON.stringify(obj);
  res.writeHead(code, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(payload),
    "Cache-Control": "no-store",
  });
  res.end(payload);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on("data", (chunk) => {
      size += chunk.length;
      if (size > 64 * 1024) {
        reject(new Error("Payload too large"));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}"));
      } catch (e) {
        reject(new Error("Invalid JSON body"));
      }
    });
    req.on("error", reject);
  });
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url || "/", `http://${HOST}:${PORT}`);
  try {
    if (req.method === "GET" && url.pathname === "/health") {
      const providers = detectProviders();
      const defaultProvider = pickDefaultProvider(providers);
      return sendJson(res, 200, {
        ok: true,
        service: "geniusboard-backend",
        uptimeMs: Date.now() - STARTED_AT,
        defaultProvider,
        defaultModel: DEFAULT_MODELS[defaultProvider],
        providers,
      });
    }

    if (req.method === "GET" && url.pathname === "/models") {
      return sendJson(res, 200, {
        ok: true,
        defaults: DEFAULT_MODELS,
        suggested: SUGGESTED_MODELS,
      });
    }

    if (req.method === "POST" && url.pathname === "/suggest") {
      const body = await readBody(req);
      const result = await handleSuggest(body);
      console.log(
        `[GeniusBoard] /suggest provider=${result.provider} model=${result.model} cached=${result.cached} ms=${result.latencyMs} completions=${JSON.stringify(result.completions)} ac=${result.autocorrect ? `${result.autocorrect.original}->${result.autocorrect.replacement}` : "none"}`
      );
      return sendJson(res, 200, result);
    }

    return sendJson(res, 404, { ok: false, error: "Not found" });
  } catch (err) {
    return sendJson(res, 500, {
      ok: false,
      error: err?.message || String(err),
    });
  }
});

server.listen(PORT, HOST, () => {
  const providers = detectProviders();
  const def = pickDefaultProvider(providers);
  console.log(`[GeniusBoard] Backend listening on http://${HOST}:${PORT}`);
  console.log(`[GeniusBoard] Default provider: ${def} (${DEFAULT_MODELS[def]})`);
  console.log(
    `[GeniusBoard] Auth status: openai=${providers.openai.authMode || "none"}, claude=${providers.claude.authMode || "none"}, gemini=${providers.gemini.authMode || "none"}`
  );
});
