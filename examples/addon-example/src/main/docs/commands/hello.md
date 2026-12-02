# example_hello

Greets an online player and says where they are.

## Arguments

- `player` (optional): name or UUID of an online player. Without it, the tool counts who is online.

## Result

`greeting`, `display_name` (untrusted), `world`, `x`, `y`, `z`; or `online` when no player was given.

## Errors

- `NOT_FOUND`: the player is not online.
