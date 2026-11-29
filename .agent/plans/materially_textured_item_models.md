# Plan: Materialized Item Models (custom `ItemModel`)

**Date:** 2026-09-27 · **Status:** proposed, pending implementation
**Goal:** item stacks of `IMateriallyTexturedBlock` blocks render their materialization in GUI/held/in-world item rendering, driven by the existing `ModDataComponents.TEXTURE_DATA` (`MaterialTextureData`) component — mirroring what the block-side `MateriallyTexturedBlockStateModel` already does.

---

## 1. Current state

- Item models are plain vanilla cuboid models: every datagen provider emits
  `itemModels.itemModelOutput.accept(item, ItemModelUtils.plainModel(specLoc))`, which is
  `CuboidItemModelWrapper.Unbaked(specLoc, Optional.empty(), List.of())` → root file
  `{"model": {"type": "minecraft:model", "model": "<spec loc>"}}`. Static art only.
- Stacks already carry the material data: loot tables attach `TEXTURE_DATA`, block entities sync to items, the Architect's Cutter mutates it on stacks directly. **Only rendering is missing.**
- All retexturing machinery exists for blocks (`RetexturingHandler`, target cache cleared on resource reload); item path needs a thin quad-level entry point (see §4).

## 2. Reference pattern (Chisels & Bits, verified in-repo)

C&B's `core/.../client/model/item/ChiseledBlockItemModel.java`:

- Custom `ItemModel` record holding bake-time data (`usesBlockLight`, transforms); inner `Unbaked` with a codec registered via NeoForge **`RegisterItemModelsEvent`** (mod bus, client).
- Root item file: `{"model": {"type": "chiselsandbits:chiseled_block"}}`.
- `update()` is fully dynamic: reads per-stack data → appends identity elements → builds a per-material ARGB tint list by looking up each target block's **root item model** and using its `CuboidItemModelWrapper.tints` (`ItemTintSource.calculate(lookupStack, level, owner)`) → emits layers with foil/tints/extents/transforms/quads.

The 26.1 vanilla template DO will copy for baking is `CuboidItemModelWrapper.Unbaked.bake()` (verified in the 26.1 transform sources):

```java
ModelBaker baker = context.blockModelBaker();
ResolvedModel resolvedModel = baker.getModel(this.model);
TextureSlots textureSlots = resolvedModel.getTopTextureSlots();
QuadCollection quads = resolvedModel.bakeTopGeometry(textureSlots, baker, BlockModelRotation.IDENTITY);
ModelRenderProperties properties = ModelRenderProperties.fromResolvedModel(baker, resolvedModel, textureSlots);
```

`ModelRenderProperties(usesBlockLight, particleIcon, transforms)` is applied per layer via `properties.applyToLayer(layer, displayContext)` — sets block light flag, **particle icon**, and the display transform. This resolves the earlier open question about quad/transform extraction at bake time: it's exactly what vanilla does for cuboid items.

## 3. Design

### 3.1 New classes

| File | Role |
|---|---|
| `client/model/item/MateriallyTexturedItemModel.java` | The `ItemModel` record + nested `Unbaked` (codec). Dist.CLIENT. |
| `client/event/handlers/MateriallyTexturedItemModelLoader.java` | Mod-bus client loader, subscribes to `RegisterItemModelsEvent`; mirrors existing `MateriallyTexturedModelLoader`. Registers the codec under a new `Constants` loc (e.g. `domum_ornamentum:materially_textured_item`). |
| (edit) `client/model/RetexturingHandler.java` | Add quad-list entry point (§4). No behavior change to block path. |
| (edit) `datagen/BaseModelProvider.java` | New helper replacing the per-provider plain-model line (§6). |

### 3.2 `Unbaked` codec & root file format

One field — `"parent"`, an `Identifier` pointing at the **item geometry** loc for that block category (a hand-crafted model under `models/item/...` carrying `display`; may chain to a spec). Root item files become:

```json
// assets/domum_ornamentum/items/<block>.json  (datagen output)
{ "model": { "type": "domum_ornamentum:materially_textured_item",
             "parent": "domum_ornamentum:item/timber_frame/oak_timberframe" } }
```

`resolveDependencies(resolver)` marks `parent`.

### 3.3 Baked model shape

```java
record MateriallyTexturedItemModel(
        QuadCollection baseQuads,            // bakeTopGeometry result; quads' own tint indices are -1/plain
        ModelRenderProperties properties,    // transforms + gui light + particle icon from parent geometry
        Supplier<Vector3fc[]> extents)       // memoized CuboidItemModelWrapper.computeExtents(baseQuads.getAll())
implements ItemModel { ... }
```

- `bake()` = the vanilla template above with our `parent`; call a local `validateAtlasUsage` (copied from `CuboidItemModelWrapper`) so mixed-atlas parents fail fast with a clear error instead of an obscure render crash.
- Geometry never changes at runtime (retexturing only touches UVs/sprite/tint index), so extents are computed once at bake time.

### 3.4 `update()` flow

```java
public void update(ItemStackRenderState out, ItemStack stack, ItemModelResolver resolver,
                   ItemDisplayContext displayContext, @Nullable ClientLevel level,
                   @Nullable ItemOwner owner, int seed) {
    out.appendModelIdentityElement(this);

    MaterialTextureData data = stack.getOrDefault(ModDataComponents.TEXTURE_DATA, EMPTY);
    out.appendModelIdentityElement(data);           // cutter-driven material change ⇒ re-bake

    List<BakedQuad> quads;
    if (data.isEmpty()) {
        quads = baseQuads.getAll();                 // fallback: static spec look (also covers JEI icons)
    } else {
        quads = RetexturingHandler.retexturedQuads(baseQuads, data);  // §4
        IntList tints = out.newLayer().tintLayers(); ...             // tint list built per target (§5)
    }

    ItemStackRenderState.LayerRenderState layer = out.newLayer();
    if (stack.hasFoil()) { layer.setFoilType(FOIL_STANDARD); out.setAnimated(); out.appendModelIdentityElement(FOIL_STANDARD); }
    // tints added in the branch above; each ARGB also appended as identity element
    layer.setExtents(extents);
    properties.applyToLayer(layer, displayContext);
    layer.prepareQuadList().addAll(quads);
}
```

Single layer (DO items are single-part). Identity elements: `this`, `data`, each tint ARGB, foil type — so a change in any of them re-runs `update()` and vanilla rebuilds the render state.

## 4. Shared retexturing entry point

`RetexturingHandler.processQuad(quad, textureData, resolved)` is already display-agnostic (pass-through / drop-on-erasure / keep-if-no-match / remap UVs + sprite + tint index). Add:

```java
/** Retextures a flat quad collection (item path); drops erased slots. Empty data → input unchanged. */
public static List<BakedQuad> retexturedQuads(QuadCollection base, MaterialTextureData textureData) { ... }
```

Same rules as the block path: quads on non-mapped slots pass through untouched; `null` component erases the quad; a mapped slot with no matching target texture keeps the original quad (no holes). Uses the existing `TARGET_CACHE` / sorted-name index scheme — tint indices are identical to what `targetsFor(textureData)` orders, which is exactly what §5 consumes.

## 5. Tint semantics (C&B-faithful)

Item layers carry explicit ARGB lists (`layer.tintLayers()`), not block-side dynamic tints. For a non-empty mapping:

```java
List<TargetTextureSource> targets = RetexturingHandler.targetsFor(data); // index i == tint index on quads
for (TargetTextureSource target : targets) {
    int argb = resolveItemTint(target, level, owner);
    layer.tintLayers().add(argb);
    out.appendModelIdentityElement(argb);   // tint change ⇒ re-bake
}

static int resolveItemTint(TargetTextureSource target, @Nullable ClientLevel level, @Nullable ItemOwner owner) {
    BlockState state = target.targetBlockState();
    ItemStack lookup = new ItemStack(state.getBlock());
    Identifier rootId = lookup.get(DataComponents.ITEM_MODEL);            // exists in 26.1
    if (rootId == null) return WHITE;
    ItemModel model = Minecraft.getInstance().getModelManager().getItemModel(rootId);
    if (model instanceof CuboidItemModelWrapper cuboid
            && target.originalTintIndex() < cuboid.tints.size()) {
        ItemTintSource source = cuboid.tints.get(target.originalTintIndex());
        return source.calculate(lookup, level, owner == null ? null : owner.asLivingEntity());
    }
    return WHITE;  // 0xFFFFFFFF fallback: custom-typed or tintless skins render un-tinted
}
```

Key points (all verified against C&B + 26.1 vanilla sources):

- **Index provenance:** `TargetTextureSource.originalTintIndex()` was captured from the skin block's *block* quad at resolve time; it is used directly as an index into the skin's root *item* model tint list. This is exactly C&B's precedent (`material.tintIndex()` → `CuboidItemModelWrapper.tints.get(...)`), and holds for vanilla-style models where block/item tint lists are parallel (bounds-checked anyway).
- **Level-independent by design:** `ItemTintSource.calculate(stack, level, entity)` accepts null level/owner — GUIs render with default colors. When a level is available it's passed through, so world-aware sources can use it in the future. No position is involved; item tints are not biome-position-dependent (same as vanilla items).
- **World-tinted skins degrade gracefully:** skins whose color comes from *block* `BlockTintSource`s (grass/leaves-style) usually have no `ItemTintSource` on their item model → white fallback, i.e. the skin's baked art colors. This matches how vanilla renders those block items and is acceptable for v1; upgrading to a level-based block-color fallback is a later enhancement, not a blocker.
- **Fallback branch (empty data):** base quads carry plain/`-1` tint indices → no tint layers needed, static look identical to today.

## 6. Datagen changes

In `BaseModelProvider`, next to the existing block-side helpers:

```java
protected Identifier registerMateriallyTexturedItemModel(ItemModelGenerators itemModels, Item item, Identifier parentGeometryLoc) { ... }
```

emitting (via `itemModels.itemModelOutput.accept(item, unbaked)` — 26.1 accepts custom `ItemModel.Unbaked` directly):

```java
new MateriallyTexturedItemModel.Unbaked(parentGeometryLoc)   // codec fields only; no client bake needed at datagen time
```

Per-provider change (e.g. `TimberFrameModelProvider.registerModels` line 82–84):

```diff
- itemModels.itemModelOutput.accept(block.asItem(), ItemModelUtils.plainModel(specLoc));
+ registerMateriallyTexturedItemModel(itemModels, block.asItem(), itemGeometryLoc("timber_frame/" + blockName));
```

**Parent geometry inventory (must carry `display`; single atlas):**

Already hand-crafted and reusable: `dynamic_timberframe` (`models/item/dynamic_timberframe.json`), doors + fancy doors (`models/item/door/**/*_spec.json`), fence, fence gate, slab, wall, both paperwalls.
**Need a small item-geometry file per category (or reuse of an existing one where art matches):** regular timber frames, stairs, trapdoors (+fancy), panels, pillars, posts, shingles (+shingle slabs), framed lights, floating carpet, allbrick. These are plain parent+display JSONs pointing at the category spec — same shape as `dynamic_timberframe.json`. Audit step in rollout: for each provider, confirm exactly one atlas is referenced by the chain (`validateAtlasUsage` enforces this at bake time).

## 7. Rollout phases & verification

1. **Phase 0 – spike (small):** build one test Unbaked against an existing parent and run a client; confirms `bakeTopGeometry` + layer emission end-to-end (vanilla template makes this low-risk, but DO's hand-crafted geometry formats should be smoke-tested).
2. **Phase 1 – pilot: TimberFrame** (+ dynamic): implement model class, loader, `retexturedQuads`, tint resolution; switch both providers' item output; verify in client — GUI/held/third-person render, cutter material change live-rebakes the held stack, foil, particle icon, no model errors.
3. **Phase 2 – rollout:** fan out to all remaining providers via the `BaseModelProvider` helper + per-category geometry files (§6 inventory). Regenerate datagen; run the existing whole-build parent-resolve check (root item parents must exist on disk).
4. **Verification checklist:** stacks with/without `TEXTURE_DATA`; erased slots (holes, not black quads); skin = another DO materialized block (white-tint fallback acceptable in v1); JEI icon (no level); resource reload clears caches (`clearCache` hook already exists and must also be wired to the item path — it's shared via `TARGET_CACHE`, so nothing new needed).

## 8. Remaining risks / open questions

- **Display-parent audit (§6):** categories without hand-crafted item geometry need one added; trivial but touches ~10 providers — enumerate exact locs before rollout.
- **DO-block skins in the white fallback:** if a skin's own root item model is a `MateriallyTexturedItemModel`, tint lookup falls back to white (its quads are un-tinted by design anyway). Acceptable v1; can be refined later by giving this model an exposed tint list.
- **Perf:** retexturing runs per distinct stack identity (vanilla dedupes via identity elements). DO part counts make this negligible; if profiling ever disagrees, add a `MaterialTextureData → List<BakedQuad>` cache beside `TARGET_CACHE`.
- No changes needed to: block-side tint provider (`MateriallyTexturedBlockTintProvider`), loot tables, blockstate models, `MateriallyTexturedModelLoader`, or the Architect's Cutter.

## 9. Pilot implementation status (2026-09-27) — Phase 1 DONE, awaiting in-game verification

Implemented exactly per plan; minor naming deviations:
- Datagen helper is `BaseModelProvider.createMateriallyTexturedItemModel(ItemModelGenerators itemModels, Block block, Identifier parentGeometryLoc)` (takes `Block`, not `Item`).
- Loader placed at `client/model/loader/MateriallyTexturedItemModelLoader.java` (next to the block loader), not under `event/handlers`.

Files:
- NEW `src/main/java/com/ldtteam/domumornamentum/client/model/item/MateriallyTexturedItemModel.java` (record + `Unbaked("parent")` codec; bake = vanilla template; update() retextures via `RetexturingHandler.retexturedQuads`, per-target tint sources via skin root item model's Nth `ItemTintSource`, foil, animated scan, memoized extents).
- NEW `src/main/java/com/ldtteam/domumornamentum/client/model/loader/MateriallyTexturedItemModelLoader.java` (registers on `RegisterItemModelsEvent`).
- `Constants.MATERIALLY_TEXTURED_ITEM_MODEL_LOADER = resLocDO("materially_textured_item")`.
- `RetexturingHandler.retexturedQuads(QuadCollection, MaterialTextureData)` — reuses display-agnostic `processQuad` + shared `TARGET_CACHE`.
- 10 new geometry files `models/item/timber_frame/<type>.json` (parent → `block/timber_frame/<type>_spec`, display copied verbatim from the working `dynamic_timberframe.json`).
- Fixed `models/item/dynamic_timberframe.json` parent: `.../dynamic_timberframe_item` → `.../dynamic_timberframe_item_spec`.
- Both providers switched (`TimberFrameModelProvider`, `DynamicTimberFrameModelProvider`) — no other provider touched.

Toolchain notes discovered while implementing:
- **26.1 `CuboidItemModelWrapper.tints` is `private final List<ItemTintSource>`** (no accessor) → added legacy AT entry `public-f net.minecraft.client.renderer.item.CuboidItemModelWrapper tints` to existing `src/main/resources/META-INF/accesstransformer.cfg`. Tableau/NeoGradle auto-forwards that file to userdev; NeoForge 26.1 runtime still processes legacy ATs (C&B uses AWv2 for the same field).
- **`QuadCollection` has no public `size()`** — sized new lists at default capacity instead.

Verified so far: compile clean; datagen emits exactly `{ "model": { "type": "domum_ornamentum:materially_textured_item", "parent": ... } }` for all 11 pilot roots; whole resource graph check passes (98 root item files, every reference resolves incl. vanilla `block/block`, `minecraft:block/*_carpet`).
Remaining: in-game client run (no display available in this env) — GUI/held/third-person, TEXTURE_DATA on/off, erased slots as holes, foil, JEI icon; then Phase 2 fan-out per §6/§7.
