# The `asom` mesh commands (s3-desktop, stage A)

Linux is the only host with a control transport in this stage. Every command is one control request over the AF_UNIX socket of the running `asom-node`
(`$XDG_RUNTIME_DIR/asom/ctl.sock` in user mode, `/run/asom/ctl.sock` in system mode; the directory is 0700, 0750 for the system service group).
No daemon is running: the command says so and exits 1. Exit codes: 0 ok, 1 error or declined, 2 usage, 3 not implemented, 78 refused (FORBIDDEN, root, no transport).

| Command | Verb | Trust-raising (needs the caller's terminal) |
|---|---|---|
| `asom status [--json]` | `status` | no (a running node answers; with none, a local snapshot) |
| `asom mesh enable` / `disable` / `status` | `mesh-enable`, `mesh-disable`, `mesh-status` | enable only |
| `asom lan confirm [<interface>]` | `lan-confirm` | yes (without an interface it lists them) |
| `asom pair show` | `pair-show` | yes (prints the link and a UTF-8 half-block QR; the daemon then asks for the typed code on your terminal) |
| `asom pair join <link>` / `asom pair scan-link <link>` | `pair-join` | yes (the daemon prints the code to read out and asks to pair) |
| `asom pair confirm` | `pair-confirm` | yes |
| `asom peers [grant <peer> [--scopes infer,state] [--route on\|off] \| revoke \| suspend \| restore \| forget <peer>]`, `asom revoke <peer>` | `peers`, `peer-grant`, `peer-revoke`, `peer-suspend`, `restore`, `peer-forget` | grant and restore |
| `asom lend on` / `off` (also `asom mesh lend ...`) | `lend` | on only |
| `asom manifest show` / `share <peer>` | `manifest-show`, `manifest-share` | share |
| `asom advisor on <model>` / `off` | `advisor` | on only |
| `asom mesh trace on\|off\|export <path>` | `trace-on`, `trace-off`, `trace-export` | no |
| `asom route-log [<path>]`, `asom route-log --explain <model>` | `route-log` | no |
| `asom chat <model> <prompt...>` | `chat` (the router: this machine, paired peers) | no |
| `asom keys add <name>` / `list` / `remove <name>`, `asom unlock` | `keys-add`, `keys-list`, `keys-remove`, `unlock` | add, unlock |
| `asom ledger export <path>` | `ledger-export` | no |
| `asom doctor` | (local) | no: prints the nftables rule and reads the ruleset read-only |
| `asom identity wrap` | `identity-wrap` | BLOCKED(core): answers NOT_IMPLEMENTED |

## The trust-verb model

1. The CLI sends the request over the socket. For a trust-raising verb it also hands over its controlling terminal as an `SCM_RIGHTS` descriptor, in a one-byte preamble
   (`T` with the descriptor, `N` without). No secret is ever a frame.
2. The daemon checks the peer's user with `SO_PEERCRED` before it reads anything, takes the caller's pid from `SO_PEERCRED`, and accepts the descriptor only if it is a character
   device whose `st_rdev` equals the `tty_nr` in `/proc/<pid>/stat`. It then prompts on that terminal and reads the y/N, the typed pairing code, the key or the passphrase from it itself,
   with echo off for secrets. No descriptor, a descriptor that is not a terminal, two descriptors, or a mismatch gives FORBIDDEN, and the verb never reaches its handler.
3. **Limit T17(g):** a process of the same uid can allocate a pty, make it its controlling terminal and pass it. A verified terminal means "an interactive terminal of the calling process",
   not "a human". It stops every non-interactive caller (a raw socket client, `setsid`, a script with stdin from `/dev/null`, a client that passes some other descriptor).
4. Exports (`ledger export`, `mesh trace export`, `route-log <path>`) are streamed back as chunk frames and written by the CLI as its own uid with `O_CREAT|O_EXCL|O_NOFOLLOW`, mode 0600. An
   existing path or a symlink is refused. No command carries a path to the daemon.
5. JDK internals: the descriptor number of the socket channel is read through `--add-opens java.base/sun.nio.ch=ALL-UNNAMED`, which the installed launchers and the app-image pass. Without it the
   handoff is unavailable and every trust-raising verb stays FORBIDDEN (the safe failure; the message says why).

## Limits that belong to this stage

- The listener: `MeshNode` (core) binds its listener in `enable()`, and dialing needs the node enabled, so a borrowing node keeps the confirmed-interface listener bound for the request plus a short
  linger (3 s). It is closed otherwise. See docs/s3/DESKTOP.md ERR-S3-DK-2.
- Borrowing plans with DECLARED class priors and the peer's banded STATE; the cloud tier is empty (no provider has a key the node can use yet).
- `asom pair show --name` is refused: the device name is the host name.

## `asom-node --interactive` (stage C, D-S3-14): the owner console of the node itself

`asom-node --mode=user --interactive` (any OS) runs the node and, in the same process, a read-eval loop on the node's OWN terminal. Each line is one of the verbs above, without the leading `asom`
(`mesh enable`, `lan confirm ifindex:3`, `pair join "<link>"`, `peers grant <tag> --scopes infer,state`, `lend on`, `chat <model> "<prompt>"`, `keys add <name>`, ...; `help`, `exit`). It is parsed by the same
`MeshCli` and answered by the same `MeshControlHandler` as the control socket; the difference is the caller: the console of the process that owns the mesh. The y/N, the typed code, the key and the
passphrase are read from that console (echo off for secrets) and never become frames or log lines. Output goes to the console, never to stdout of the launcher.

- It needs a real terminal (`System.console()`, and `Console.isTerminal()` where the JDK has it). From a pipe, a service or a script it exits 78: `--interactive needs a real console`.
- On Windows it is the only place trust-raising verbs run (the socket refuses them). On macOS it is the only one until the tty handoff is built. On Linux both exist; the socket path stays the default for services.
- The trust gate is not in front of it, because there is no socket: a process that can type at this console IS the owner. A same-uid process that allocates its own pty can start its own node and do the same
  (the T17(g) limit, unchanged); it cannot reach an already running node's console.
- A node started with `--interactive` still binds the control socket where the host has one, so `asom status` and the exports work beside the console.
