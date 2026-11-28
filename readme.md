MorninggloryClip
=========
A binary patch distribution system for Paper.

MorninggloryClip is the launcher for the Lophine Minecraft server. It uses a [bsdiff](http://www.daemonology.net/bsdiff/) patch
between the vanilla Minecraft server and the modified Paper server to generate the Paper Minecraft server immediately
upon first run. Once the Paper server is generated it loads the patched jar into Paperclip's own class loader, and runs
the main class.

This avoids the legal problems of the GPL's linking clause.

The patching overhead is avoided if a valid patched jar is found in the cache directory.
It checks via sha256 so any modification to those jars (or updated launcher) will cause a repatch.

ExtendModule System
-------------------

MorninggloryClip supports a modular patch system based on the `@ExtendModule` annotation. Patches marked with
`@ExtendModule(module = "xxx", part = "yyy")` are applied as secondary patches after all base patches, and can be
toggled at runtime.

The `patches.list` format has an optional 8th tab-separated column indicating the part identifier. Entries without
this column (or with an empty value) are treated as base patches and always applied.

### Disabling Parts

To disable a module slice at runtime, pass the `disablePart` system property:

```
java -Dmorninggloryclip.disablePart=carpet -jar lophine.jar
```

Multiple parts can be disabled with comma or semicolon separation:

```
java -Dmorninggloryclip.disablePart=carpet;replay -jar lophine.jar
```

When a part is disabled, its secondary patches are skipped and the server jar is rebuilt from the base (version 1)
result using vanilla as the ground truth. This is handled automatically by hash validation during patch application.

### Patch Application Order

1. **Base patches** (`part` empty): vanilla → version 1 (server with all non-ExtendModule changes)
2. **Part patches** (`part` set): version 1 → version 1 + part (applied sequentially in part-name order)

Parts must not modify the same files unless explicitly designed to chain. Conflicts between part patches are
reported as hash validation failures.

Runtime Configuration
---------------------

| Property | Description |
|----------|-------------|
| `morninggloryclip.enable.mixin` | Enable Leaves Plugin mixin environment |
| `morninggloryclip.disablePart` | Comma/semicolon-separated list of parts to disable |
| `morninggloryclip.disable.auto-update` | Skip automatic clip update on start |
| `morninggloryclip.useMojangSource` | Force Mojang download source only |
| `morninggloryclip.downloadContext` | Override download-context file name |
| `morninggloryclip.server.restart` | Internal flag for in-place server restart |
| `bundlerRepoDir` | Custom directory for extracted jars and cache |
| `bundlerMainClass` | Override the server main class |

Building
--------

Building MorninggloryClip creates a runnable jar, but the jar will not contain the MorninggloryClip config file or patch data.
This project consists simply of the launcher itself, the [ComfreyWeight Gradle plugin](https://github.com/LophineLabs/ComfreyWeight)
(a fork of [paperweight](https://github.com/PaperMC/paperweight)) generates the patch and config file and inserts it into
the jar provided by this project, creating a working runnable jar.

ComfreyWeight is responsible for separating `@ExtendModule` patches at build time and emitting the extended `patches.list`
format with part identifiers.

Requirements
------------

- Java 25 or above (enforced at launch by the `java6` bootstrap entry point)
