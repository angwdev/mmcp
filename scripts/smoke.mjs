#!/usr/bin/env node
// MMCP smoke suite. Runs against a live endpoint; adapts to whichever modules are active.
//
//   MMCP_URL=http://host:8765/mcp MMCP_TOKEN=... node scripts/smoke.mjs [--read-only] [--shutdown]
//
//   --read-only   only READ tools (safe for the live server)
//   --shutdown    also stop the server during a long-poll; needs MMCP_STOP_CMD (shell command that stops it)
//   MMCP_READONLY_TOKEN   if set, checks that a read-only token cannot reach a WRITE tool
import { execSync } from 'node:child_process';
import { McpClient } from './mcp-client.mjs';

const url = process.env.MMCP_URL ?? 'http://127.0.0.1:8765/mcp';
const token = process.env.MMCP_TOKEN;
const readOnly = process.argv.includes('--read-only');
const doShutdown = process.argv.includes('--shutdown');
if (!token) {
  console.error('set MMCP_TOKEN');
  process.exit(2);
}

let pass = 0, fail = 0, skip = 0;
const ok = (name, detail = '') => { pass++; console.log(`PASS  ${name}${detail ? '  — ' + detail : ''}`); };
const bad = (name, detail = '') => { fail++; console.log(`FAIL  ${name}${detail ? '  — ' + detail : ''}`); };
const skipped = (name, why) => { skip++; console.log(`SKIP  ${name}  — ${why}`); };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const c = new McpClient(url, token);

async function call(tool, args = {}) {
  return c.call(tool, args);
}

async function expectOk(name, tool, args, check) {
  try {
    const r = await call(tool, args);
    if (r.isError) return bad(name, `${r.data?.error?.code}: ${r.data?.error?.message}`), null;
    if (check) {
      const why = check(r.data);
      if (why) return bad(name, why), r.data;
    }
    ok(name);
    return r.data;
  } catch (e) {
    bad(name, e.message);
    return null;
  }
}

async function expectError(name, tool, args, code) {
  try {
    const r = await call(tool, args);
    if (r.isError && (!code || r.data?.error?.code === code)) return ok(name, r.data?.error?.code ?? r.text.slice(0, 80));
    bad(name, r.isError ? `got ${r.data?.error?.code}` : 'expected an error');
  } catch (e) {
    bad(name, e.message);
  }
}

/**
 * Two-step call: preview, then confirm. The suite makes more confirmations than MMCP's destructive rate limit allows
 * per minute (limits.destructive-per-minute), so a RATE_LIMITED answer waits for the window once and tries again.
 */
async function confirmed(tool, args, retried = false) {
  const p = await call(tool, args);
  const r = p.isError || !p.data.confirm_token ? p : await call(tool, { ...args, confirm_token: p.data.confirm_token });
  if (!retried && r.isError && r.data?.error?.code === 'RATE_LIMITED') {
    console.log(`      (${tool}: destructive rate limit reached; waiting 61 s)`);
    await sleep(61_000);
    return confirmed(tool, args, true);
  }
  return r;
}

/** citizens module: a shopkeeper with two offers, read back, refusals, remove and restore. Near the body (loaded chunks). */
async function citizensScenario(pos) {
  const location = { x: Math.floor(pos.x) + 3.5, y: Math.floor(pos.y), z: Math.floor(pos.z) + 3.5, world: pos.world };
  const made = await expectOk('npc_create shopkeeper', 'npc_create', { name: 'SmokeShop', type: 'villager', profession: 'farmer',
    template: 'shopkeeper', location }, (d) => (d.npc?.spawned && d.backup ? null : JSON.stringify(d).slice(0, 120)));
  if (!made) return;
  const id = made.npc.id;
  await expectOk('npc_shop sell item', 'npc_shop', { action: 'set_item', id, slot: 0, display: 'minecraft:bread', amount: 16,
    cost: [{ levels: 1 }] });
  await expectOk('npc_shop buy item', 'npc_shop', { action: 'set_item', id, slot: 1, display: 'minecraft:wheat', name: 'Sell wheat',
    cost: [{ item: 'minecraft:wheat', amount: 32 }], result: [{ levels: 2 }] });
  const shopOk = (d) => {
    const items = d.pages?.[0]?.items ?? [];
    if (items.length !== 2) return `${items.length} items`;
    if (!d.open_on_right_click) return 'does not open on right-click';
    if (items[0].result?.[0]?.items?.[0]?.count !== 16 || items[1].cost?.[0]?.items?.[0]?.count !== 32) return JSON.stringify(items);
    return null;
  };
  await expectOk('npc_shop get (2 items read back)', 'npc_shop', { action: 'get', id }, shopOk);
  await expectError('npc_edit refuses click tags', 'npc_edit', { action: 'holograms', id, lines: ['<click:run_command:/op x>hi'] }, 'FORBIDDEN');
  await expectError('npc_shop trader refuses level cost', 'npc_shop', { action: 'set_item', id, type: 'trader', slot: 2,
    display: 'minecraft:apple', cost: [{ levels: 1 }] }, 'INVALID_ARGUMENT');
  const cmd = await call('npc_commands', { action: 'add', id, command: 'say hi <p>', as: 'player' });
  if (!cmd.isError && cmd.data.preview?.as === 'player' && cmd.data.confirm_token) ok('npc_commands preview', cmd.data.preview.meaning);
  else bad('npc_commands preview', JSON.stringify(cmd.data).slice(0, 160));
  const rm = await confirmed('npc_remove', { id });
  if (rm.isError || !rm.data.backup) return bad('npc_remove (two-step)', JSON.stringify(rm.data).slice(0, 160));
  ok('npc_remove (two-step)');
  const back = await confirmed('npc_restore', { id, backup: rm.data.backup });
  if (!back.isError && back.data.restored?.id === id && back.data.shop_restored) ok('npc_restore (two-step)');
  else bad('npc_restore (two-step)', JSON.stringify(back.data).slice(0, 160));
  await expectOk('restored shop read back', 'npc_shop', { action: 'get', id }, shopOk);
  const clean = await confirmed('npc_remove', { id });
  if (clean.isError) bad('npc cleanup', clean.data?.error?.code);
}

/** executableitems module: an item created, given an ability, given to the body, read back; refusals; ADMIN preview; remove and restore. */
async function eiScenario(body) {
  const id = 'mmcp_smoke_blade';
  const existing = await call('ei_query', { action: 'get', id });
  if (!existing.isError) await confirmed('ei_remove', { id });
  const made = await expectOk('ei_item create', 'ei_item', { action: 'create', id, material: 'iron_sword', name: '&bSmoke Blade',
    lore: ['&7Made by the smoke test'], enchantments: { sharpness: 2 } }, (d) => (d.loaded && d.backup ? null : JSON.stringify(d).slice(0, 160)));
  if (!made) return;
  const createdBackup = made.backup;
  await expectOk('ei_activator add (allowlisted lines)', 'ei_activator', { action: 'add', id, trigger: 'PLAYER_HIT_ENTITY',
    entity_commands: ['PARTICLE particle:SNOWFLAKE quantity:5', 'DAMAGE 2'], player_commands: ['ACTIONBAR &bFrost 2'], cooldown_seconds: 2 },
    (d) => (d.item?.activators?.[0]?.write_tier_editable === true ? null : JSON.stringify(d.item?.activators).slice(0, 200)));
  await expectError('ei_activator refuses a console command', 'ei_activator', { action: 'add', id, trigger: 'PLAYER_RIGHT_CLICK',
    player_commands: ['give %player% diamond 64'] }, 'FORBIDDEN');
  await expectError('ei_activator refuses a mini-command off the allowlist', 'ei_activator', { action: 'add', id, trigger: 'PLAYER_RIGHT_CLICK',
    player_commands: ['GIVE_MONEY 1000'] }, 'FORBIDDEN');
  await expectError('ei_item refuses click tags', 'ei_item', { action: 'edit', id, lore: ['<click:run_command:/op x>hi'] }, 'FORBIDDEN');
  await expectError('ei_item refuses what ExecutableItems would not load', 'ei_item', { action: 'edit', id,
    attributes: [{ attribute: 'NOT_AN_ATTRIBUTE', amount: 1 }] }, 'INVALID_ARGUMENT');
  await expectOk('ei_give to the body', 'ei_give', { id, to: body }, (d) => (d.kind === 'agent_body' && d.given === 1 ? null : JSON.stringify(d)));
  await expectOk('ei_query get (read back)', 'ei_query', { action: 'get', id },
    (d) => (d.fields?.material === 'IRON_SWORD' && d.fields?.enchantments?.sharpness === 2 && d.activators?.length === 1 ? null : JSON.stringify(d.fields)));
  const pre = await call('ei_activator_commands', { id, activator: 'activator0', list: 'player', lines: ['SUDO spawn', 'ACTIONBAR &bFrost 2'] });
  if (!pre.isError && pre.data.confirm_token && pre.data.preview?.lines?.[0]?.runs?.includes('as the player')) ok('ei_activator_commands preview');
  else bad('ei_activator_commands preview', JSON.stringify(pre.data).slice(0, 200));
  await expectError('ei_activator_commands refuses a blocked server line', 'ei_activator_commands',
    { id, activator: 'activator0', list: 'player', lines: ['op %player%'] }, 'FORBIDDEN');
  await expectError('ei_activator_commands refuses a blocked command nested in AROUND', 'ei_activator_commands',
    { id, activator: 'activator0', list: 'player', lines: ['AROUND 5 true op %around_target%'] }, 'FORBIDDEN');
  const nested = await call('ei_activator_commands', { id, activator: 'activator0', list: 'player', lines: ['AROUND 5 true SEND_MESSAGE hi'] });
  if (!nested.isError && nested.data.confirm_token) ok('ei_activator_commands accepts AROUND with a harmless nested line (preview)');
  else bad('ei_activator_commands accepts AROUND with a harmless nested line (preview)', JSON.stringify(nested.data).slice(0, 200));
  const rm = await confirmed('ei_remove', { id });
  if (rm.isError || !rm.data.backup) return bad('ei_remove (two-step)', JSON.stringify(rm.data).slice(0, 160));
  ok('ei_remove (two-step)');
  const back = await confirmed('ei_restore', { backup: rm.data.backup });
  if (!back.isError && back.data.items?.[id] === 'loaded') ok('ei_restore (two-step)'); else bad('ei_restore (two-step)', JSON.stringify(back.data).slice(0, 160));
  // The backup taken before the item existed deletes it again: undo of create, and the cleanup.
  const undo = await confirmed('ei_restore', { backup: createdBackup });
  if (!undo.isError && undo.data.items?.[id] === 'removed') ok('ei_restore of the create backup removes the item');
  else bad('ei_restore of the create backup removes the item', JSON.stringify(undo.data).slice(0, 160));
}

/** denizen module: a task written, checked, loaded, run, removed and restored, under scripts/mmcp/smoke/. */
async function denizenScenario() {
  const path = 'smoke/mmcp_smoke.dsc';
  const good = 'mmcp_smoke_task:\n    type: task\n    definitions: who\n    script:\n    - define greeting "Hello <[who]>"\n'
    + '    - determine <[greeting]>\n';
  const broken = 'mmcp_smoke_task:\n    type: task\n    script:\n    - narratt "typo"\n';
  await expectOk('denizen_script_check good script', 'denizen_script_check', { content: good, path },
    (d) => (d.ok && d.errors === 0 && d.scripts?.[0] === 'mmcp_smoke_task' ? null : JSON.stringify(d).slice(0, 200)));
  await expectError('denizen_script write refuses a script with errors', 'denizen_script', { action: 'write', path, content: broken }, 'INVALID_ARGUMENT');
  await expectError('denizen_script refuses a path outside mmcp/', 'denizen_script', { action: 'write', path: '../evil.dsc', content: good }, 'INVALID_ARGUMENT');
  const w = await expectOk('denizen_script write + reload', 'denizen_script', { action: 'write', path, content: good },
    (d) => (d.loaded_scripts?.includes('mmcp_smoke_task') && d.backup && d.load ? null : JSON.stringify(d).slice(0, 240)));
  if (!w) return;
  if ((w.load.errors_here ?? []).length) bad('denizen load errors for the smoke file', JSON.stringify(w.load.errors_here));
  const run = await confirmed('denizen_run', { task: 'mmcp_smoke_task', definitions: { who: 'Smoke' } });
  if (!run.isError && run.data.finished && JSON.stringify(run.data.determinations ?? '').includes('Hello Smoke')) {
    ok('denizen_run task (two-step)', `${run.data.output?.length ?? 0} debug lines`);
  } else bad('denizen_run task (two-step)', JSON.stringify(run.data).slice(0, 240));
  const line = await confirmed('denizen_run', { line: 'define smoke_value 42' });
  if (!line.isError && line.data.finished) ok('denizen_run line (two-step)'); else bad('denizen_run line (two-step)', JSON.stringify(line.data).slice(0, 200));
  await expectError('denizen_run unknown task', 'denizen_run', { task: 'mmcp_no_such_task_xyz' }, 'NOT_FOUND');
  const rm = await confirmed('denizen_script', { action: 'remove', path });
  if (rm.isError || !rm.data.backup) return bad('denizen_script remove (two-step)', JSON.stringify(rm.data).slice(0, 200));
  ok('denizen_script remove (two-step)');
  await expectOk('removed script is gone', 'denizen_script', { action: 'list' },
    (d) => (d.files?.some((f) => f.path === path) ? 'still listed' : null));
  const back = await confirmed('denizen_script', { action: 'restore', backup: rm.data.backup, path });
  if (!back.isError && back.data.restored?.includes(path)) ok('denizen_script restore (two-step)');
  else bad('denizen_script restore (two-step)', JSON.stringify(back.data).slice(0, 200));
  await expectOk('restored script loaded again', 'denizen_script', { action: 'list' },
    (d) => (d.files?.find((f) => f.path === path)?.scripts?.includes('mmcp_smoke_task') ? null : JSON.stringify(d.files)));
  const clean = await confirmed('denizen_script', { action: 'remove', path });
  if (clean.isError) bad('denizen cleanup', clean.data?.error?.code);
}

try {
  const init = await c.connect('mmcp-smoke');
  ok('initialize', `${init.serverInfo.name} ${init.serverInfo.version}, protocol ${init.protocolVersion}`);
  const tools = await c.listTools();
  const names = new Set(tools.map((t) => t.name));
  ok('tools/list', `${tools.length} tools`);
  const has = (t) => names.has(t);

  // ------------------------------------------------------------------ core reads
  const cat = await expectOk('mmcp_catalog', 'mmcp_catalog', {});
  // MMCP's internal modules (the agent) and addons (MMCP's own module plugins and third-party ones) alike.
  const active = new Set([...(cat?.modules ?? []), ...(cat?.addons ?? [])].filter((m) => m.state === 'ACTIVE').map((m) => m.id));
  console.log(`      active modules: ${[...active].join(', ') || 'none'}`);
  await expectOk('server_status', 'server_status', {}, (d) => (d.performance?.tps_1m > 0 ? null : 'no TPS'));
  await expectOk('world_get list', 'world_get', {}, (d) => (d.worlds?.length ? null : 'no worlds'));
  await expectOk('plugin_info list', 'plugin_info', {}, (d) => (d.plugins?.some((p) => p.name === 'MMCP') ? null : 'MMCP missing'));
  await expectOk('registry_search', 'registry_search', { registry: 'item', query: 'diamond_sword' }, (d) => (d.results?.includes('minecraft:diamond_sword') ? null : 'not found'));
  await expectOk('command_search', 'command_search', { query: 'gamemode' });
  await expectOk('entity_list group_by', 'entity_list', { group_by: 'type' });
  await expectOk('player_list', 'player_list', {});
  await expectOk('scoreboard_get', 'scoreboard_get', {});
  await expectOk('events_poll', 'events_poll', { limit: 5 });
  await expectOk('block_get', 'block_get', { positions: [{ x: 0, y: 0, z: 0 }], load_chunks: true });
  await expectOk('block_scan histogram', 'block_scan', { mode: 'histogram', around: { x: 8, y: 64, z: 8 }, radius: 2, load_chunks: true });
  await expectError('unknown argument rejected', 'server_status', { bogus: 1 });

  // ------------------------------------------------------------------ one query per active module
  const moduleQueries = {
    luckperms: ['luckperms_query', { action: 'groups' }],
    worldguard: ['worldguard_query', { action: 'list' }],
    agent: ['agent_observe', {}],
    vault: ['vault_query', { action: 'provider' }],
    essentials: ['essentials_query', { action: 'warps' }],
    placeholderapi: ['placeholderapi_query', { action: 'expansions' }],
    coreprotect: ['coreprotect_query', { action: 'block', x: 0, y: 0, z: 0, radius: 5, limit: 5 }],
    worldedit: ['worldedit_query', { action: 'info' }],
    citizens: ['npc_query', { action: 'list' }],
    denizen: ['denizen_query', { action: 'list' }],
    decentholograms: ['decentholograms_query', { action: 'list' }],
    squaremap: ['squaremap_query', { action: 'worlds' }],
    chunky: ['chunky_query', { action: 'tasks' }],
    tab: ['tab_query', {}],
    floodgate: ['floodgate_query', { action: 'prefix' }],
    jobs: ['jobs_query', {}],
    executableitems: ['ei_query', { action: 'list' }],
    realisticseasons: ['realisticseasons_query', {}],
    chatcontrol: ['chatcontrol_query', { action: 'status' }],
  };
  const needsPlayer = { sentinel: 'needs a Citizens NPC id', mcmmo: 'needs a known player', mypet: 'needs an online player',
    minepacks: 'needs a known player', unlimitednametags: 'write-only, needs an online player' };
  for (const id of active) {
    if (moduleQueries[id]) await expectOk(`module ${id}`, ...moduleQueries[id]);
    else if (needsPlayer[id]) skipped(`module ${id}`, needsPlayer[id]);
  }

  // ------------------------------------------------------------------ addons: skills, docs, prompts, resources
  await expectOk('skill_get list', 'skill_get', {}, (d) => (Array.isArray(d.skills) ? null : 'no skills array'));
  await expectError('docs_get unknown uri', 'docs_get', { uri: 'mmcp://docs/nope/x' }, 'NOT_FOUND');
  const addons = new Map([...(cat?.modules ?? []), ...(cat?.addons ?? [])].map((a) => [a.id, a]));
  if (addons.get('example')?.state === 'ACTIVE') {
    await expectOk('addon example tool', 'example_hello', {}, (d) => (typeof d.online === 'number' ? null : 'no count'));
    await expectOk('addon skill', 'skill_get', { name: 'example-greet' }, (d) => (d.text?.includes('example_hello') ? null : 'no text'));
    await expectOk('addon docs_search', 'docs_search', { query: 'greet player', addon: 'example' },
      (d) => (d.results?.[0]?.uri === 'mmcp://docs/example/commands/hello' ? null : JSON.stringify(d.results?.[0])));
    await expectOk('addon docs_get section', 'docs_get', { uri: 'mmcp://docs/example/commands/hello', section: 'errors' },
      (d) => (d.text?.startsWith('## Errors') ? null : d.text));
    try {
      const prompts = await c.listPrompts();
      if (prompts.some((p) => p.name === 'example-greet')) ok('prompts/list', `${prompts.length}`);
      else bad('prompts/list', 'example-greet missing');
      const got = await c.getPrompt('example-greet', { player: 'Steve' });
      const text = got.messages?.[0]?.content?.text ?? '';
      if (text.includes('player: Steve')) ok('prompts/get'); else bad('prompts/get', text.slice(0, 80));
      const res = await c.listResources();
      if (res.some((r) => r.uri === 'mmcp://docs/example/index')) ok('resources/list', `${res.length}`);
      else bad('resources/list', 'mmcp://docs/example/index missing');
      const page = await c.readResource('mmcp://docs/example/commands/hello');
      if (page.contents?.[0]?.text?.includes('# example_hello')) ok('resources/read (nested page)'); else bad('resources/read (nested page)');
    } catch (e) {
      bad('prompts/resources', e.message);
    }
  } else {
    skipped('addon example', 'mmcp-addon-example is not installed (dev-deploy.sh full copies it)');
  }
  const citizensAddon = addons.get('citizens')?.state === 'ACTIVE';
  if (citizensAddon) {
    await expectOk('module citizens npc_query', 'npc_query', { action: 'list' }, (d) => (Array.isArray(d.npcs) ? null : 'no list'));
    await expectOk('module citizens skill', 'skill_get', { name: 'citizens-shopkeeper' }, (d) => (d.text?.includes('npc_shop') ? null : 'no text'));
    await expectOk('module citizens docs_search', 'docs_search', { query: 'sell items for money shop', addon: 'citizens' },
      (d) => (d.results?.[0]?.uri === 'mmcp://docs/citizens/shops' ? null : JSON.stringify(d.results?.[0])));
  } else {
    skipped('module citizens', 'the citizens module is not active');
  }
  const denizenAddon = addons.get('denizen')?.state === 'ACTIVE';
  if (denizenAddon) {
    await expectOk('denizen_meta command', 'denizen_meta', { action: 'command', query: 'narrate' },
      (d) => (d.command?.syntax?.startsWith('narrate') && d.command.min_args === 1 ? null : JSON.stringify(d).slice(0, 160)));
    await expectOk('denizen_meta tag trace', 'denizen_meta', { action: 'tag', query: '<player.inventory.size>' },
      (d) => (d.valid && d.trace?.length === 3 && d.trace[1].returns === 'InventoryTag' ? null : JSON.stringify(d.trace)));
    await expectOk('denizen_meta bad tag part', 'denizen_meta', { action: 'tag', query: '<player.nonexistent_tag_xyz>' },
      (d) => (d.valid === false ? null : JSON.stringify(d).slice(0, 160)));
    await expectOk('denizen_meta event line', 'denizen_meta', { action: 'event', query: 'on player breaks block with:diamond_pickaxe' },
      (d) => (d.matched && d.best?.name === 'player breaks block' ? null : JSON.stringify(d).slice(0, 160)));
    await expectError('denizen_meta unknown command', 'denizen_meta', { action: 'command', query: 'narratt' }, 'NOT_FOUND');
    await expectOk('denizen_script_check finds mistakes', 'denizen_script_check',
      { content: 'x_smoke_world:\n    type: world\n    events:\n        on player braeks block:\n        - narratt hi\n' },
      (d) => (!d.ok && d.findings?.some((f) => f.code === 'unknown_command' && f.line === 5)
        && d.findings.some((f) => f.code === 'event_missing') ? null : JSON.stringify(d.findings)));
    await expectOk('module denizen skill', 'skill_get', { name: 'denizen-write-a-script' }, (d) => (d.text?.includes('denizen_script_check') ? null : 'no text'));
    await expectOk('module denizen docs_search', 'docs_search', { query: 'narrate text to a player', addon: 'denizen' },
      (d) => (d.results?.some((r) => r.uri === 'mmcp://docs/denizen/commands/narrate') ? null : JSON.stringify(d.results?.slice(0, 3))));
    await expectOk('module denizen catalog status', 'mmcp_catalog', { module: 'denizen' },
      (d) => ((d.modules?.[0] ?? d.addons?.[0])?.status?.docs_build === '7314' ? null : JSON.stringify((d.modules?.[0] ?? d.addons?.[0])?.status)));
  } else {
    skipped('module denizen', 'the denizen module is not active');
  }
  const eiAddon = addons.get('executableitems')?.state === 'ACTIVE';
  if (eiAddon) {
    await expectOk('ei_query list', 'ei_query', { action: 'list', limit: 5 }, (d) => (Array.isArray(d.items) && d.total >= 0 ? null : 'no list'));
    await expectOk('ei_query schema mini_commands', 'ei_query', { action: 'schema', section: 'mini_commands', list: 'player', contains: 'SEND_MESSAGE' },
      (d) => (d.lists?.player?.some((c) => c.name === 'SEND_MESSAGE' && c.tier === 'write') ? null : JSON.stringify(d.lists).slice(0, 160)));
    await expectOk('ei_query schema triggers', 'ei_query', { action: 'schema', section: 'triggers', contains: 'PLAYER_HIT_ENTITY' },
      (d) => (d.triggers?.[0]?.extra_lists?.includes('entity_commands') ? null : JSON.stringify(d.triggers).slice(0, 160)));
    await expectOk('ei_query schema keys (live SCore catalog)', 'ei_query', { action: 'schema', section: 'keys', contains: 'unbreakable' },
      (d) => (d.matched > 0 ? null : 'no keys'));
    await expectOk('module executableitems skill', 'skill_get', { name: 'ei-custom-weapon' }, (d) => (d.text?.includes('ei_activator') ? null : 'no text'));
    await expectOk('module executableitems docs_search', 'docs_search', { query: 'console command allowlist mini-command tier', addon: 'executableitems' },
      (d) => (d.results?.[0]?.uri?.startsWith('mmcp://docs/executableitems/') ? null : JSON.stringify(d.results?.[0])));
  } else {
    skipped('module executableitems', 'the executableitems module is not active');
  }
  const mypetAddon = addons.get('mypet')?.state === 'ACTIVE';
  if (mypetAddon) {
    await expectOk('mypet_query types', 'mypet_query', { action: 'types' },
      (d) => (d.types?.some((t) => t.type === 'Wolf') ? null : JSON.stringify(d).slice(0, 160)));
    await expectOk('mypet_query skilltrees summary', 'mypet_query', { action: 'skilltrees' },
      (d) => (d.skilltrees?.length && d.note && !d.skilltrees.some((t) => t.description) ? null : JSON.stringify(d).slice(0, 160)));
    await expectOk('mypet_query skilltrees for Wolf', 'mypet_query', { action: 'skilltrees', type: 'Wolf' },
      (d) => (d.skilltrees?.length && d.skilltrees.length < 124 && !d.note ? null : JSON.stringify(d).slice(0, 160)));
    await expectOk('mypet_query backups', 'mypet_query', { action: 'backups' }, (d) => (Array.isArray(d.backups) ? null : 'no list'));
    await expectError('mypet_query offline player', 'mypet_query', { player: 'NoSuchPlayerSmoke' }, 'NOT_FOUND');
    await expectError('mypet_command offline owner', 'mypet_command', { action: 'call', player: 'NoSuchPlayerSmoke' }, 'NOT_FOUND');
    await expectError('mypet_restore unknown backup', 'mypet_restore', { backup: 'no-such-backup' }, 'NOT_FOUND');
    await expectOk('module mypet skill', 'skill_get', { name: 'mypet-care' }, (d) => (d.text?.includes('mypet_command') ? null : 'no text'));
    await expectOk('module mypet docs_search', 'docs_search', { query: 'agent body attack pet owner rule', addon: 'mypet' },
      (d) => (d.results?.[0]?.uri === 'mmcp://docs/mypet/agent' ? null : JSON.stringify(d.results?.[0])));
    await expectOk('module mypet in catalog', 'mmcp_catalog', { module: 'mypet' },
      (d) => ((d.modules?.[0] ?? d.addons?.[0])?.skills?.includes('mypet-care') ? null : 'mypet module has no skills listed'));
  } else {
    skipped('module mypet', 'the mypet module is not active');
  }

  // ------------------------------------------------------------------ read-only token
  let ro = null;
  let roReadOnly = false;
  if (process.env.MMCP_READONLY_TOKEN) {
    ro = new McpClient(url, process.env.MMCP_READONLY_TOKEN);
    await ro.connect('mmcp-smoke-ro');
    const roTools = await ro.listTools();
    roReadOnly = roTools.length > 0 && roTools.every((t) => t.annotations?.readOnlyHint);
    if (roReadOnly) ok('read-only token lists only READ tools', `${roTools.length}`);
    else bad('read-only token lists only READ tools', roTools.filter((t) => !t.annotations?.readOnlyHint).map((t) => t.name).join(','));
  }
  // The refusal checks below call WRITE tools with real arguments: only with a token that is proven read-only, or a
  // wrong token in MMCP_READONLY_TOKEN would change the server (the live one, in a --read-only run).
  if (process.env.MMCP_READONLY_TOKEN && !roReadOnly) {
    skipped('read-only token refusals', 'the token in MMCP_READONLY_TOKEN can see non-READ tools; not calling them');
  }
  if (process.env.MMCP_READONLY_TOKEN && roReadOnly) {
    const aq = await ro.call('audit_query', {});
    if (aq.isError && aq.data?.error?.code === 'TIER_DENIED') ok('read-only token refused on audit_query');
    else bad('read-only token refused on audit_query', JSON.stringify(aq.data).slice(0, 200));
    const r = await ro.call('block_set', { blocks: [{ x: 0, y: 100, z: 0, block: 'minecraft:stone' }] });
    if (r.isError && r.data?.error?.code === 'TIER_DENIED') ok('read-only token refused on WRITE tool');
    else bad('read-only token refused on WRITE tool', JSON.stringify(r.data));
    if (citizensAddon) {
      for (const [tool, args] of [['npc_shop', { action: 'clear', id: 0 }], ['npc_commands', { action: 'clear', id: 0 }]]) {
        const d = await ro.call(tool, args);
        if (d.isError && d.data?.error?.code === 'TIER_DENIED') ok(`read-only token refused on ${tool}`);
        else bad(`read-only token refused on ${tool}`, JSON.stringify(d.data));
      }
    }
    if (denizenAddon) {
      for (const [tool, args] of [['denizen_script', { action: 'list' }], ['denizen_run', { line: 'define x 1' }]]) {
        const d = await ro.call(tool, args);
        if (d.isError && d.data?.error?.code === 'TIER_DENIED') ok(`read-only token refused on ${tool}`);
        else bad(`read-only token refused on ${tool}`, JSON.stringify(d.data));
      }
      const chk = await ro.call('denizen_script_check', { content: 'a_smoke_task:\n    type: task\n    script:\n    - narrate hi\n' });
      if (!chk.isError && chk.data.ok) ok('read-only token may use denizen_script_check'); else bad('read-only token may use denizen_script_check', JSON.stringify(chk.data));
    }
    if (eiAddon) {
      for (const [tool, args] of [['ei_item', { action: 'create', id: 'x', material: 'STONE' }],
        ['ei_activator', { action: 'remove', id: 'x', activator: 'a' }], ['ei_give', { id: 'x', to: 'x' }],
        ['ei_activator_commands', { id: 'x', activator: 'a', list: 'player', lines: [] }]]) {
        const d = await ro.call(tool, args);
        if (d.isError && d.data?.error?.code === 'TIER_DENIED') ok(`read-only token refused on ${tool}`);
        else bad(`read-only token refused on ${tool}`, JSON.stringify(d.data));
      }
    }
    if (mypetAddon) {
      for (const [tool, args] of [['mypet_command', { action: 'call', player: 'x' }], ['mypet_edit', { action: 'heal', player: 'x' }],
        ['mypet_remove', { player: 'x', pet: 'x' }], ['mypet_restore', { backup: 'x' }]]) {
        const d = await ro.call(tool, args);
        if (d.isError && d.data?.error?.code === 'TIER_DENIED') ok(`read-only token refused on ${tool}`);
        else bad(`read-only token refused on ${tool}`, JSON.stringify(d.data));
      }
    }
  }
  if (ro) await ro.close();
  else skipped('read-only token', 'MMCP_READONLY_TOKEN not set');

  if (readOnly) {
    console.log(`\n${pass} passed, ${fail} failed, ${skip} skipped (read-only run)`);
    await c.close();
    process.exit(fail ? 1 : 0);
  }

  // ------------------------------------------------------------------ audit index
  await expectOk('audit_query sees this run', 'audit_query', { since: '30m', tool: 'mmcp_catalog', limit: 3 },
    (d) => (d.totals?.tool_calls > 0 && d.rows?.[0]?.client === 'mmcp-smoke' ? null : JSON.stringify(d).slice(0, 200)));
  await expectOk('audit_query group_by tool', 'audit_query', { since: '30m', group_by: 'tool', limit: 0 },
    (d) => (d.groups?.length > 3 && d.rows?.length === 0 ? null : JSON.stringify(d).slice(0, 200)));
  await expectError('audit_query refuses a bad time', 'audit_query', { since: 'yesterday' }, 'INVALID_ARGUMENT');

  // ------------------------------------------------------------------ write path
  const bad401 = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' });
  if (bad401.status === 401) ok('no token → 401'); else bad('no token → 401', `HTTP ${bad401.status}`);

  if (denizenAddon) await denizenScenario();

  if (active.has('agent')) {
    const body = 'SmokeBot';
    await call('agent_despawn', { name: body });
    const sp = await expectOk('agent_spawn', 'agent_spawn', { name: body, x: 20, z: 0 }, (d) => (d.spawned ? null : 'not spawned'));
    if (sp) {
      const y = Math.round(sp.position.y);
      const g = await expectOk('agent_goto 30 blocks', 'agent_goto', { name: body, x: 50, y, z: 0, wait_seconds: 45 },
        (d) => (d.state === 'DONE' && d.result?.outcome === 'ARRIVED' ? null : `${d.state} ${d.result?.outcome} ${JSON.stringify(d.error ?? '')}`));
      const pos = g?.result?.position ?? sp.position;
      const bx = Math.floor(pos.x) + 1, bz = Math.floor(pos.z) + 1, by = Math.floor(pos.y);
      await expectOk('give items to body', 'inventory_edit', { player: body, ops: [
        { op: 'give', item: 'minecraft:diamond_pickaxe' }, { op: 'give', item: 'minecraft:oak_planks', count: 8 }] });
      await expectOk('agent_place', 'agent_place', { name: body, x: bx, y: by, z: bz, item: 'minecraft:oak_planks' },
        (d) => (d.now?.startsWith('minecraft:oak_planks') ? null : `now=${d.now} ${d.note ?? ''}`));
      await expectOk('placed block observed', 'block_get', { positions: [{ x: bx, y: by, z: bz }] },
        (d) => (d.blocks?.[0]?.type === 'minecraft:oak_planks' ? null : d.blocks?.[0]?.type));
      await call('agent_inventory', { name: body, action: 'select', slot: 0 });
      await expectOk('agent_break', 'agent_break', { name: body, x: bx, y: by, z: bz, wait_seconds: 30 },
        (d) => (d.result?.broken ? null : JSON.stringify(d.result ?? d.error)));
      await expectOk('broken block observed', 'block_get', { positions: [{ x: bx, y: by, z: bz }] },
        (d) => (d.blocks?.[0]?.type === 'minecraft:air' ? null : d.blocks?.[0]?.type));
      const before = (await call('events_poll', { limit: 1 })).data?.next ?? 0;
      await expectOk('agent_chat', 'agent_chat', { name: body, message: 'smoke test hello' });
      await sleep(500);
      await expectOk('chat event observed', 'events_poll', { after: before, types: ['chat'] },
        (d) => (d.events?.some((e) => e.player === body && e.message?.text === 'smoke test hello') ? null : 'no matching chat event'));
      await expectError('agent_chat refuses commands', 'agent_chat', { name: body, message: '/op SmokeBot' }, 'FORBIDDEN');

      if (active.has('worldguard')) {
        const r = 'mmcp_smoke';
        await confirmed('worldguard_remove', { region: r });
        await expectOk('worldguard create region', 'worldguard_edit', { action: 'create', region: r,
          min: { x: bx - 1, y: by - 5, z: bz - 1 }, max: { x: bx + 1, y: by + 5, z: bz + 1 } });
        await expectError('body break inside region → FORBIDDEN', 'agent_break', { name: body, x: bx, y: by - 1, z: bz }, 'FORBIDDEN');
        const rm = await confirmed('worldguard_remove', { region: r });
        if (!rm.isError) ok('worldguard_remove (two-step)'); else bad('worldguard_remove (two-step)', rm.data?.error?.code);
      }
      if (citizensAddon) await citizensScenario(pos);
      if (eiAddon) await eiScenario(body);
      await expectOk('agent_despawn', 'agent_despawn', { name: body });
    }
  } else {
    skipped('agent scenario', 'agent module not active');
  }

  // ------------------------------------------------------------------ shutdown during a long-poll
  if (doShutdown) {
    if (!process.env.MMCP_STOP_CMD) {
      skipped('shutdown', 'MMCP_STOP_CMD not set');
    } else {
      const waiter = c.call('events_wait', { timeout_seconds: 60, types: ['mmcp.none'] }).catch((e) => ({ thrown: e.message }));
      await sleep(1500);
      const t0 = Date.now();
      execSync(process.env.MMCP_STOP_CMD, { stdio: 'ignore' });
      const r = await waiter;
      const secs = ((Date.now() - t0) / 1000).toFixed(1);
      if (r.isError && r.data?.error?.code === 'SERVER_STOPPING') ok('events_wait during shutdown → SERVER_STOPPING', `${secs}s`);
      else if (r.thrown) ok('events_wait during shutdown → connection closed', `${secs}s`);
      else bad('events_wait during shutdown', JSON.stringify(r.data));
    }
  }
} catch (e) {
  bad('smoke run', e.stack);
} finally {
  await c.close();
}
console.log(`\n${pass} passed, ${fail} failed, ${skip} skipped`);
process.exit(fail ? 1 : 0);
