# Syncing `meridian-protocol` to a Hytale build

`meridian-protocol` is a 1:1 mirror of the server's `com.hypixel.hytale.protocol`
package, with a single mechanical change: the package is rewritten to
`meridian.protocol`. The proxy decodes packets with this copy, so a version
mismatch does not fail loudly — it misparses structs (a `BlockType` size drift
alone is enough to empty the block catalog and write `Unknown` for every block).

## Source of truth: the shared source

Hytale's server source is published, so **nothing is decompiled any more**:

```
B:\Job\dev\_java\hypixel\hytale-shared-source        # git repo, real source
├── HytaleServer/Protocol/
│   ├── src/main/java/com/hypixel/hytale/protocol/   # handwritten: Packet, io/*
│   └── target/generated-sources/java/.../protocol/  # generated: packets, structs, enums
└── ...
```

Two branches track the two patchlines: `pre-release` (weekly) and `release`.
Check out the one being synced; `Protocol/protocol-version.json` and the
generated `ProtocolSettings.java` carry the CRC and build number.

Server jars to run against still live at
`B:\Job\dev\_java\Hytale-Server-Unpacked-latest\hytale-server-unpacked\history`
(`0.6.0-pre.N.jar` / `0.5.N.jar`).

## Regenerating the tree

Both source roots are copied, the package is rewritten, and CRLF endings are
preserved. `io/netty/*` is skipped — the proxy runs its own Netty pipeline and
those classes pull in server-only QUIC types.

```sh
SRC=/b/Job/dev/_java/hypixel/hytale-shared-source/HytaleServer/Protocol
DST=<repo>/meridian-protocol/src/main/java/meridian/protocol
rm -rf "$DST" && mkdir -p "$DST"
for FROM in "$SRC/target/generated-sources/java/com/hypixel/hytale/protocol" \
            "$SRC/src/main/java/com/hypixel/hytale/protocol"; do
  (cd "$FROM" && find . -name '*.java' | while read -r f; do
    case "$f" in ./io/netty/*) continue ;; esac
    mkdir -p "$DST/$(dirname "$f")"
    sed -e 's/com\.hypixel\.hytale\.protocol/meridian.protocol/g' \
        -e 's/\r$//' -e '$!s/$/\r/' "$FROM/$f" > "$DST/$f"
  done)
done
# Hytale's own version stamp (crc as uint32 + buildNumber); the pom guard checks against it
cp "$SRC/../../Protocol/protocol-version.json" "$DST/../../../resources/protocol-version.json"
```

The `$!` matters: the generated files end without a final newline, and a plain
`s/$/\r/` leaves a lone `\r` after the closing brace. Git's CRLF normalisation
only touches `\r\n` pairs, so every file in the tree then shows up as modified.

### The one local patch

`Packet.java` must extend the module-facing marker so Layer-2 modules can hold an
opaque packet reference:

```java
public interface Packet extends meridian.api.packet.Packet {
```

That is the whole patch set. Everything else is verbatim — do not hand-edit
generated files; they are overwritten on the next sync.

## After regenerating

1. Check the file list against the upstream diff. `git status` in
   `meridian-protocol` should name exactly the files that
   `git diff --name-status <old-sync> <new-sync>` names under the two roots in
   the shared source, plus the pom and `protocol-version.json`. An extra file
   means the tree had drifted: `io/PacketIO.java` changed upstream in build 232,
   but the 242 sync missed it, and it was only caught at 251.
2. Build the whole chain with `clean` (`protocol → core → proxy → launcher →
   modules`). To build working trees before anything is pushed, point an umbrella
   recipe at local paths with no branch column. Plain `mvn package` without
   `clean` silently skips recompilation when only the dependency jar changed,
   and reports a false success.
3. The compiler finds renamed and removed fields. It does **not** find fields
   that were *added*: a packet the proxy builds with a no-arg constructor now
   carries new fields at their defaults. Diff the field lists of every protocol
   type the proxy constructs and confirm each new field's default is the
   behaviour you want.
4. Check `ProtocolSettings` moved to the expected CRC/build. `ConnectObserver`
   only logs on mismatch, so a wrong sync point shows up as misparsed packets
   rather than a refused connection.

## The CRC in text is unsigned

`ProtocolSettings.PROTOCOL_CRC` is a signed Java int, but everywhere the CRC is written
down it is the unsigned uint32 of the same bits: Hytale's own `Protocol/protocol-version.json`
and its discovery heartbeat, the `meridian-protocol` pom version, `meridian.protocol.version`
in consumer poms, `crc` in the umbrella `versions/*.conf`, `builtFor` in module.json, and the
catalog (whose builder only accepts `\d+` versions). The first negative CRC was build 209
(0.6.3): -423274174 signed = 3871693122 unsigned. `ModuleManager.speaksOurProtocol` and the
launcher's `ProxyBuild.crcOf` mask to uint32 before comparing; the pom guard checks the
version against the json copy (and the json's buildNumber against `ProtocolSettings`), so it
never has to convert.

Bump checklist: the `meridian-protocol` pom version; the `meridian.protocol.version` property
in the poms that depend on the protocol — meridian-proxy, meridian-core and
meridian-client-control (the umbrella and CI override it with `-D`, but a plain local `mvn` build
reads the pin and can pull a stale protocol out of `~/.m2`); the `crc` in the umbrella's
`versions/<game>.conf` (an exact file wins over the `X.Y.X` wildcard, which matters once two
builds of one minor differ, as 0.6.0-pre.13 and 0.6.3 do).

## `PROTOCOL_VERSION` is the QUIC ALPN

Separate from the CRC and the build number, `ProtocolSettings.PROTOCOL_VERSION`
is what goes on the wire as the ALPN token. The server (`QUICTransport`,
`QuicheListener`) advertises `"hytale/" + PROTOCOL_VERSION` plus the previous
version, and `QuicheConnection.initChannel` **rejects any connection whose
negotiated ALPN version is lower than its own** — `ClientOutdated`, with a
`client.general.disconnect.clientOutdated` message.

Both proxy legs therefore have to move with it. They read `HytaleAlpn.CURRENT` /
`HytaleAlpn.PREVIOUS`, which derive from `ProtocolSettings`, so a sync carries
them automatically — but only if `meridian-proxy` is **recompiled**: those are
compile-time constants and get inlined into the class file. Another reason the
`clean` build is not optional.

Symptom of a stale ALPN: the QUIC/TLS handshake reports SUCCESS, then the peer
immediately sends a clean application close (error 0) and not a single game
packet is ever decoded. Version 2 → 3 happened between build 100 and build 208.

## Current sync point

Build **299**, CRC **2063586476** (signed the same, the top bit is clear), protocol version 3 - 395
packets. Taken from the `release` branch (`0.8.0`, Sync 2026-12-10; `0.8.0-pre.8` is the same build)
onto `main` / `line/0.8.X`. The umbrella recipe is the `versions/0.8.X.conf` wildcard. The next
pre-release, `0.9.0-pre.1`, is build 303 (CRC 25930551) and not synced yet.

Changes from build 277 to 299 (core adapted in the same step; the tree's file list matched the
upstream diff one to one):

- Handshake, framing and ALPN (3) unchanged; no packet id moved. `DismountNPC` (294) is renamed
  `Dismount`, same id and layout.
- **Chunk grids.** Besides the world's own grid (network id 0, `ChunkGrid.MAIN_CHUNK_GRID_NETWORK_ID`)
  the server can attach a bounded grid of chunks to an entity: `AddBoundedChunkGrid` (124, ToClient)
  and `RemoveChunkGrid` (125, ToClient). Every chunk packet names its grid in a leading
  `chunkGridNetworkId` int: `SetChunk`, `SetColumn`, `SetFluids`, `SetChunkHeightmap`,
  `SetChunkTintmap`, `SetChunkEnvironments`, `SetAbsentChunks`, `ServerSetBlock(s)`,
  `ServerSetFluid(s)`, `ServerSetHeight(s)`, `UnloadChunk(s)`, `UnloadSection`,
  `UpdateBlockDamage(s)`, `SetBlockAnimationSpeeds`, `SetBlockMusicEmitter` (each fixed block +4),
  and so do `InteractionChainData` / `InteractionSyncData` (the block an interaction aimed at);
  `PlaySoundEvent3D.attachedChunkGridNetworkId` is nullable. A grid's coordinates are its own, so
  core's `ChunkGrids.foreign` keeps every packet about another grid out of the world model
  (chunk tracker, `WorldChunks`, keep-loaded view, container and target-block tracking); the client
  gets them untouched. Chains core builds leave the id at 0, and a retargeted template is reset to 0.
- **`EntityStatUpdate` is polymorphic**: `EntityStatOp` is gone, each operation is its own subclass
  (`EntityStatInitUpdate`, `...PutModifierUpdate`, `...RemoveModifierUpdate`, `...AddUpdate` with
  `amount`, `...SetUpdate`, `...MinimizeUpdate`, `...MaximizeUpdate`, `...ResetUpdate`,
  `...MinUpdate`, `...MaxUpdate`), all with `predictable`. The old `Remove` operation has no
  successor. Core's `StatSheet` and `ClientSpoofImpl` switch on the class.
- `MovementStates` 4 -> 5 bytes (`passenger`, `turningLeft`, `turningRight`), so `ClientMovement`
  is 117 -> 119 and every `SetMovementStates` / movement component differs on the wire. The bot
  leaves the new flags false.
- Input actions: `UpdateInputActionConfigs` (95, ToClient) and `ClientInputAction` (126, ToServer);
  `SyncInteractionChain.inputActionId` / `inputActionTrigger` (default `Started`) pick the root of
  the new `InteractionType.ServerInputAction` (28, appended); other types ignore them.
- Fields that became non-null (no nullable bit any more): `ServerMessage.message`,
  `UpdateTime.gameTime`, `UpdateKnownRecipes.known`, `BuilderToolState.id`, `ItemCategory.id`,
  `ItemSoundSet.id` / `soundEventIndices`. A packet the proxy builds must fill them.
- Smaller: `NameplateUpdate.color`, `ServerPlayerListPlayer.nameColor`, `MountedUpdate.anchorNodeName`,
  `Model.blockCollisionEffects` (`BlockCollisionEffect` / `...Rule` / `BlockCollisionContact`),
  `EntityEffect.modelAttachments` / `cosmeticsToHide`, `DisplayDebug.text`; particle, ambience and
  `DebugFlags` fields. Handwritten `io/`: `ZstdNative` loads its library through the new
  `ZstdPlatform`; no wire effect.

The previous sync point was build 277 (`0.8.0-pre.5`, Sync 2026-11-12, CRC 2536706760), changes
from 272 below. `0.8.0-pre.6` and `pre.7` were never synced.

Changes from build 272 to 277 (nothing the proxy, core or a module needs to adapt to; no code
changes - the tree's file list matched the upstream diff one to one):

- Handshake, `io/*` wire format and ALPN (3) unchanged; no packet id moved or was removed.
- New: `SpawnFluidParticleSystem` (186, ToClient, Default; fixed 30 bytes). `EmoteItemAttachment`
  in `ProtocolEmote` (so `UpdateEmotes` differs on the wire, `MAX_SIZE` 65536038 -> 1677721600).
  `BlockParticleEvent` gained `Physics(9)` as a non-last value. Asset editor workspace types
  (`AssetEditorWorkspaceDefinition` and its windows / dock items).
- `io/StreamPriority` (new) and a default `ChannelConnection.updateStreamPriority(StreamPriority)`;
  `PacketStatsRecorder`'s channel key is deprecated (the Netty transport goes in 0.9.0). The proxy
  only uses `PacketStatsRecorder.NOOP`.

The previous sync point was build 272 (`0.8.0-pre.4`), changes from 264 below.

Changes from build 264 to 272 (core adapted in the same step):

- Handshake, `io/*` wire format and ALPN (3) unchanged. `io/ConnectionHandler` changed upstream
  (server-side bookkeeping).
- Every `Update*` asset packet that carried `maxId` lost it (fixed block 4 bytes shorter):
  `UpdateBlockTypes`, `UpdateEmotes`, `UpdateInteractions`, `UpdateRootInteractions`, sound /
  audio / environment / weather / model-VFX and the rest. A 264 decoder misreads all of them -
  core saw no root interactions and no block types. Core's `WorldStateImpl` no longer reads or
  sends `maxId`.
- `JoinWorld` lost `minSectionY` / `maxSectionY` (fixed 26 -> 17 bytes). `ClientTeleport` gained
  `isMountedTeleport` (core's teleport sends `false`).
- Removed: `ApplyKnockback` (164). Id 206 is `NotifyServersideUIPropertyChanged` now (was
  `ExecuteServersidePageCommand`), 207 is `ExecuteServersideUICommand` (was
  `ExecuteServersideHudCommand`). New: `RegisterServersideGlobalResources` (237) and
  `UnregisterServersideGlobalResources` (265), both ToClient; `UISurfaceKind`.
- Builder tools: only range checks (`BuilderToolRotateClipboard.angle` within +-360 and similar);
  the layout is unchanged.
- Mounts reworked (`BlockMountType` / `MountController` gone, `MovementControllerType` new);
  trigger volumes gained `TriggerVolumeCooldownMode` (an enum now, default `PerEntity`) and
  `TriggerVolumeEntityTargetType`; `ClientRuleVolume.rules`.

The 0.7 release stays on build **258** / CRC **3908406161** (signed -386561135; `release` Sync
2026-10-12, unchanged through Sync 2026-10-21): `line/0.7.X` in `meridian-protocol` and
`meridian-core`, recipe `versions/0.7.X.conf`. `meridian-world-downloader` is Layer 2 (api +
core-api only), so CI builds it once from the tag and ignores its `line/*` branches; its 242 chunk
adaptation sits only on `line/0.7.X` (its `main` is still the 0.6 code), which has to be sorted out
before its first release.

The `0.7.0-pre.5.1` freeze (build 251 / CRC 2982205573, `line/0.7.0-pre.5.1`) is dropped: the
pre-release patchline moved on to 0.8. Builds before 251: 232 (`0.7.0-pre.2`, CRC 322808978), 242
(`0.7.0-pre.3`, CRC 3666756532), 245 (`0.7.0-pre.4`, CRC 1902590056).

Changes from build 258 to 264 (nothing the proxy, core or a module needs to adapt to; no code changes):

- Handshake, `io/*`, ALPN (3), packet ids and compression flags are unchanged; no packet was added,
  removed or renumbered; chunk/map blobs untouched.
- `ItemBase.effectsTooltip` (nullable `ItemEffectsTooltip`: `FormattedMessage[] effects`,
  `cooldownS`) - 32 variable fields, variable block at 298 (was 294), so `UpdateItems` differs on the
  wire. Core's `BuilderSelectionImpl` builds a look-only `ItemBase`; the new field stays null there,
  which is what it wants.
- `ItemAbility.descriptionValues` (`Map<String, AbilityDescriptionValue>`: `attribute`, `value`,
  `scaling`), new enum `AbilityDescriptionScaling` (`Replace` / `Multiply`).
- `ProjectileConfig`: nullable `hitSphere` (`HitSphere.radius`), `hitBoxScale`,
  `minimumHitBoxDimension`; fixed block 174 -> 190.
- `AssetEditorRequestDataset` / `AssetEditorRequestDatasetReply`: `name` is non-null now (no
  nullable-bits byte).
- Server side, not protocol: the default transport is `QUICHE`, which skips inbound
  `PacketAdapters` filters (server plugins only; the proxy is a plain QUIC peer).

The 0.6 line stays on build **209** / CRC **3871693122** (signed -423274174): every live 0.6
build shares it - `0.6.0-pre.13.1` (the hotfix that moved it off 245610536) and `0.6.0`..`0.6.3`
on `release`. Its recipe is the `versions/0.6.X.conf` wildcard; build 208 (`0.6.0-pre.13`,
CRC 245610536) matches no installed game any more. 208 -> 209 only added `ConfigureIcePeer`
(254, ToServer) and two default methods on `ServerListener`.

Changes from build 251 to 258 (nothing the proxy, core or a module touches; no code changes):

- Handshake, `io/*`, ALPN (3), chunk/map blob formats and the world-switch packet order are
  unchanged. No id or enum value moved; nothing was removed or renamed.
- Five portal UI packets on Default: `OpenPortalSummonPage` (257, ToClient), `PortalSummonPageResult`
  (258, ToServer), `OpenPortalActivePage` (259, ToClient), `PortalActivePageResult` (263, ToServer),
  `OpenPortalErrorPage` (264, ToClient); `Page` gains `PortalSummon` (11), `PortalActive` (12),
  `PortalError` (13).
- `MapMarkerComponent` subtype 4, `CompassAlertComponent` (`image`, `durationSeconds`,
  `timeoutSeconds`, `tint`) - a 251 decoder throws on a marker carrying one.
- `ConditionInteraction.gliding` (constructor +1; fixed block 29 -> 30, every slot and null bit
  after `flying` shifted - its wire form inside `UpdateInteractions` differs from 251).
- `RaycastSelector.distanceAttribute` (nullable string, now variable-size).
- Server side, not protocol: datagrams to a non-loopback peer are capped at 1200 bytes.

Changes from build 242 to 251 (nothing the proxy, core or a module touches; no code changes):

- Handshake untouched: `Connect` / auth / `ClientReferral` / `ServerInfo` unchanged, ALPN still 3,
  the handwritten root (`Packet`, `io/*`) has no upstream diff.
- Seven new packets: `UpdateAbilityKeywords` (94, ToClient, compressed; arrives before
  `UpdateItems` during setup), `ExecuteServersideHudCommand` (207, ToServer), `InitViewModelTypes`
  (208, ToClient), `UpdateServersideHud` (209, ToClient), `OpenChapterRewardsPage` (220, ToClient),
  `ChapterRewardsPageResult` (221, ToServer), `DismissServersidePage` (527, ToServer).
- Renumbered: `UpdateServersideUIPage` 1200 -> 205, `ExecuteServersidePageCommand` 1202 -> 206
  (`InitViewModelTypes` was 1203 in build 245). No other id moved.
- `WorldGameplayConfig` (185) is variable-size now: `WorldConfig` gained a nullable-bits byte and
  `blockedRootInteractionTagIndexes`, so its fixed fields shifted by one byte.
- `UpdateBossBar.hardMode`, bit-packed with `hide` into the byte at offset 5.
- `ItemAbility` (inside `ItemBase`): the tag / applies-to arrays became four ability-keyword
  index arrays; `AbilitySlot.Primary` renamed `Core` (same value 0); new `AbilityKeyword`.
- `StateDelta` gained a nullable `StateFade fade` (13 -> 40 bytes), which changes the wire form
  of every sound event, audio category, ambience FX and music container that embeds it.
- Serverside UI reworked: `UpdateServersideUIPage.id`, `ExecuteServersidePageCommand.pageId` ->
  `id`, `InitServersideUICommand` lost `id` and gained `HudWidgetSlot` / `order` /
  `ServersidePageLifetime`; the three `...ServersideUIProperty` commands renamed
  `...ServersideUICommand`, plus `RemoveServersideUICommand` (5) and
  `SetVisibilityServersideUICommand` (6); `UIDataValue` gained `UIFormattedMessageDataValue` (16)
  and `UIColorDataValue` (17); `Page.ChapterRewards` (10) appended.
- No server-side change to the blobs core and world-downloader parse by hand (`SetChunk`
  palettes, light octree, `SetFluids`, environments, heightmap, tintmap, `MapImage`), nor to the
  region-file formats the downloader writes.

Changes from build 227 to 242 (synced as one step at 242; `meridian-core` `WorldChunks` and
`meridian-world-downloader` were adapted to the new chunk packets in the same step):

- Six new packets, no renumbering: `UpdateBlockDamages` (117, ToClient, Chunks), `ServerSetHeight`
  (183, ToClient, Chunks), `ServerSetHeights` (184, ToClient, Chunks), `UpdateRecurringWorldEvents`
  (255, ToClient), `RemoveRecurringWorldEvents` (256, ToClient), `AssetEditorUpdateAssetPackManifest`
  (359, ToServer). Id 315 changed meaning: `AssetEditorUpdateAssetPack` (Both) became
  `AssetEditorAssetPackUpdated` (ToClient); the client->server half moved to 359.
- No enum renumbering. Appended: `ComponentUpdateType.PreventDebugScreens` (31, empty
  `PreventDebugScreensUpdate`), `Page.Chapters` (9). New: `SectionEnvironmentsMode`
  (`Uniform` / `Columns`), `MapMarkerIconSize` (`Default` / `Major`).
- `SetColumn` (138): `heightmap` is a fixed `int[1024]` inline at offset 8 (was a palette-encoded
  `byte[]`), `environments` removed, `tintmap` follows at 4104. `SetChunkHeightmap` (132) is a
  fixed 4104 bytes (`x`, `z`, `int[1024]`).
- `SetChunkEnvironments` (134) is per section now (`y` added). Payload: a `SectionEnvironmentsMode`
  byte, then one varint id (`Uniform`) or 1024 per-column run lists (`Columns`).
- Heightmap deltas: `ServerSetHeight` (world-block `x`, `z`, `height`) for one changed column,
  `ServerSetHeights` (column `x`, `z` + `SetHeightCmd{short index, int height}[]`, `index = z<<5 | x`)
  for 2..511, a full `SetChunkHeightmap` above that.
- `MapMarker`: `iconSize` (byte at 38) and nullable `compassImage`; fixed block 38 -> 39, every
  offset slot shifted by one, so the `UpdateWorldMap` marker stride is 63.
- `PortalDef.explorationSeconds` + `breachSeconds` -> `durationSeconds`; `PortalState.breaching`
  -> `bonusSeconds` (int). Music timing: `BarBeatDuration.beats` is a float, fades and
  `StateTransition.duration` / `delay` are `BarBeatDuration`, `syncTo` is `MusicSync`.
- Asset editor: `AssetEditorAssetPackSetup.packs` is `Map<String, AssetPack>`; `isReadOnly` on the
  fetch replies and `AssetInheritanceTreeNode`. Smaller: `ItemMovementSettings.extraJumpLocalSoundEventIndex`.
- Handwritten root: `io/PacketIO` (changed at 232) records the wire size of uncompressed packets in
  its stats; no wire-format effect. This file was missed by the 242 sync and only came in at 251.
- Unchanged: `SetChunk`, `SetChunkTintmap`, `SetFluids`, `UnloadChunks`, `ClearChunks`, `JoinWorld`,
  `EntityUpdates`, `MapMarkerComponent`.

Changes from build 209 to 227:

- Four new packets, no renumbering of existing ids: `UpdateBeamConfigs` (93, ToClient),
  `SelfGrantEntitlement` (123, ToClient), `WorldGameplayConfig` (185, ToClient),
  `ConfigureIcePeer` (254, ToServer, already in 209).
- `InteractionType` renumbered: `Ability4 = 5` inserted, everything from `Use` on shifted by
  one. The proxy only ever names the constants, so a regen is enough.
- `UpdatePlayerInventory` gained `abilitySlots` and `runeBag` sections (server section ids
  -11 and -12). `PlayerStateHandler` exposes them as the `AbilitySlots` / `RuneBag` panels and
  dupe-test counts them; `InventoryTracker` still mirrors only hotbar / utility / tools (all a
  forge needs). Same sync fixed `PlayerStateHandler.panel()`, which mapped `SetActiveSlot` ids
  as 0..4 while the server sends `InventoryComponent.*_SECTION_ID` (-1 hotbar, -5 utility,
  -8 tools, ...), so every active-slot update had landed on `Backpack`.
- `ShowEventTitle.isMajor` (boolean) became `style` (`EventTitleStyle`: Default / Major /
  GoblinBreach). `UpdateLanguage.language` is non-null now, max 105 bytes (Connect too).
- `ItemBase.ability` (`ItemAbility`: slot, cooldown, cost, `AbilityCostType`, tags,
  attributes); `ChangeStatInteraction` / `StatsConditionInteraction.useAbilityCost`,
  `TriggerCooldownInteraction.useAbilityCooldown`, `ChangeStateInteraction.requireBlockPlacement`,
  new `GroundedConditionInteraction`; `DurabilityOperator` renamed `ComparisonOperator`.
- `ClientFeature` lost `DisplayHealthBars` / `DisplayCombatText` / `CanHide*`; they moved
  into `CombatConfig` / `PlayerConfig` / `WorldConfig` inside `WorldGameplayConfig`.
- Smaller: `ItemGlider` dive fields, `ModelVFX.opacity`, `CombatTextUpdate.color`,
  `AOECircleSelector` / `StabSelector.sizeAttribute`, `ComponentUpdateType.PreventEmotes`,
  `WindowType.Memories`, `SwitchTo.Transparency`, `SyncPlayerPreferences.activateTriggerVolumes`.
- Codegen: every polymorphic `toObject` counts nesting through `ReadCursor.enterNested`
  (`MAX_NESTING_DEPTH = 32`, in the handwritten io tree); `ProtocolException.nestingTooDeep`.

Notable changes from the previous sync point (build 100, CRC 1316766548, the
`release-14` decompile):

- **Codegen dropped the `ByteBuf` path.** Packets no longer have
  `serialize(ByteBuf)`, `deserialize(ByteBuf, int)`, `computeBytesConsumed`,
  `isBufferTooSmall` or `validateStructure`, and `ValidationResult` is gone.
  Decoding is `toObject(MemorySegment, offset[, ReadCursor])`; `PacketRegistry
  .PacketInfo` carries only `toObject`. `PacketIO`'s framed `ByteBuf` helpers
  survive and bridge to `MemorySegment` internally, which is what the proxy uses.
- **Framing is unchanged**: `[4-byte payload length LE][4-byte packet ID LE][payload]`.
- `ClientTeleport` gained `ignoredTransformFields` / `relativeTransformFields`
  (`ModelTransformFields` bitmasks); a transform field is applied unless its bit
  is set, replacing the old "leave the sub-object null" convention.
- `MovementSettings.canFly` (boolean) became `fly` (`FlyMode`:
  `Disabled` / `Allowed` / `Forced`).
- `MovementStates` is bit-packed now — 4 bytes instead of 23, same fields plus
  `extraJumpsUsed`. The generated accessors hide this.
- `BlockType` lost `flags` (`BlockFlags` is gone) and gained `modelAnimationSpeed`;
  `JoinWorld` gained nullable `minSectionY` / `maxSectionY`; `ItemWithAllMetadata`
  gained `quality`; `ServerCameraSettings` gained `depthOfField`, `baseFov`,
  `followAttachedEntity`, `hideHeldItem`.
