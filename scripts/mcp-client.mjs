// Minimal Streamable-HTTP MCP client (no dependencies). Used by mcp.mjs and smoke.mjs.
export class McpClient {
  constructor(url, token, { protocolVersion = '2025-11-25' } = {}) {
    this.url = url;
    this.token = token;
    this.protocolVersion = protocolVersion;
    this.session = null;
    this.nextId = 1;
  }

  headers() {
    const h = {
      'Content-Type': 'application/json',
      Accept: 'application/json, text/event-stream',
      'MCP-Protocol-Version': this.protocolVersion,
    };
    if (this.token) h.Authorization = `Bearer ${this.token}`;
    if (this.session) h['Mcp-Session-Id'] = this.session;
    return h;
  }

  async post(body, { signal } = {}) {
    const res = await fetch(this.url, { method: 'POST', headers: this.headers(), body: JSON.stringify(body), signal });
    const sid = res.headers.get('mcp-session-id');
    if (sid) this.session = sid;
    if (res.status === 202) return { status: 202 };
    const text = await res.text();
    if (!res.ok) return { status: res.status, error: text };
    const ct = res.headers.get('content-type') || '';
    if (ct.includes('text/event-stream')) {
      // Take the last JSON-RPC response with our id from the SSE stream.
      let msg = null;
      for (const line of text.split('\n')) {
        if (line.startsWith('data:')) {
          try {
            const m = JSON.parse(line.slice(5).trim());
            if (m.id === body.id) msg = m;
          } catch { /* partial */ }
        }
      }
      return { status: res.status, msg };
    }
    return { status: res.status, msg: text ? JSON.parse(text) : null };
  }

  async request(method, params, opts) {
    const id = this.nextId++;
    const r = await this.post({ jsonrpc: '2.0', id, method, params }, opts);
    if (r.error || !r.msg) throw Object.assign(new Error(`HTTP ${r.status}: ${r.error ?? 'no response'}`), { status: r.status });
    if (r.msg.error) throw Object.assign(new Error(`JSON-RPC ${r.msg.error.code}: ${r.msg.error.message}`), { rpc: r.msg.error });
    return r.msg.result;
  }

  async connect(clientName = 'mmcp-script') {
    const init = await this.request('initialize', {
      protocolVersion: this.protocolVersion,
      capabilities: {},
      clientInfo: { name: clientName, version: '1' },
    });
    await this.post({ jsonrpc: '2.0', method: 'notifications/initialized' });
    return init;
  }

  async listTools() {
    return (await this.request('tools/list', {})).tools;
  }

  async listPrompts() {
    return (await this.request('prompts/list', {})).prompts;
  }

  async getPrompt(name, args = {}) {
    return this.request('prompts/get', { name, arguments: args });
  }

  async listResources() {
    return (await this.request('resources/list', {})).resources;
  }

  async listResourceTemplates() {
    return (await this.request('resources/templates/list', {})).resourceTemplates;
  }

  async readResource(uri) {
    return this.request('resources/read', { uri });
  }

  /** Returns { isError, data, text } where data is structuredContent (or parsed text). */
  async call(name, args = {}, opts) {
    const r = await this.request('tools/call', { name, arguments: args }, opts);
    const text = (r.content || []).filter((c) => c.type === 'text').map((c) => c.text).join('\n');
    let data = r.structuredContent;
    if (data === undefined) {
      try { data = JSON.parse(text); } catch { data = null; }
    }
    return { isError: !!r.isError, data, text };
  }

  async close() {
    if (!this.session) return;
    try {
      await fetch(this.url, { method: 'DELETE', headers: this.headers() });
    } catch { /* ignore */ }
  }
}
