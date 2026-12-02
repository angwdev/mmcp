#!/usr/bin/env node
// Call one MMCP tool:  MMCP_URL=... MMCP_TOKEN=... node scripts/mcp.mjs <tool> ['{"json":"args"}']
//                      node scripts/mcp.mjs --list | --prompts | --resources
//                      node scripts/mcp.mjs --prompt <name> | --read <uri>
import { McpClient } from './mcp-client.mjs';

const url = process.env.MMCP_URL ?? 'http://127.0.0.1:8765/mcp';
const token = process.env.MMCP_TOKEN;
if (!token) {
  console.error('set MMCP_TOKEN');
  process.exit(2);
}
const [tool, json] = process.argv.slice(2);
const c = new McpClient(url, token);
try {
  await c.connect();
  if (tool === '--prompts') {
    for (const p of await c.listPrompts()) console.log(`${p.name.padEnd(28)} ${p.description ?? ''}`);
  } else if (tool === '--prompt') {
    const r = await c.getPrompt(json, {});
    for (const m of r.messages) console.log(m.content?.text ?? JSON.stringify(m.content));
  } else if (tool === '--resources') {
    for (const r of await c.listResources()) console.log(`${r.uri.padEnd(44)} ${r.name ?? ''}`);
    for (const t of await c.listResourceTemplates()) console.log(`${t.uriTemplate.padEnd(44)} (template) ${t.name ?? ''}`);
  } else if (tool === '--read') {
    const r = await c.readResource(json);
    for (const x of r.contents) console.log(x.text ?? `[${x.mimeType} blob]`);
  } else if (!tool || tool === '--list') {
    for (const t of await c.listTools()) console.log(`${t.name.padEnd(28)} ${t.annotations?.readOnlyHint ? 'R' : ''}${t.annotations?.destructiveHint ? 'D' : ''}`);
  } else {
    const r = await c.call(tool, json ? JSON.parse(json) : {});
    console.log(r.data == null ? r.text : JSON.stringify(r.data, null, 2));
    if (r.isError) process.exitCode = 1;
  }
} finally {
  await c.close();
}
