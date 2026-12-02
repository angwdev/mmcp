---
name: example-greet
description: Use when asked to greet a player or say where someone is; shows how an MMCP skill is written.
arguments:
  - name: player
    description: The player to greet (name or UUID)
    required: false
---

# Greet a player

1. If no player was named, call `example_hello` without arguments to see who is online, and ask which one.
2. Call `example_hello` with `player` set. If it returns NOT_FOUND, the player is offline: say so.
3. Reply with the greeting and, in one short phrase, where they are (world and rough position).

For what the tool returns, read `references/fields.md`. The addon's docs page
`mmcp://docs/example/commands/hello` has the same in reference form.
