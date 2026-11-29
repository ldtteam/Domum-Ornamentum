package com.ldtteam.domumornamentum.client.model.item;

import com.google.common.base.Suppliers;
import com.ldtteam.domumornamentum.client.model.RetexturingHandler;
import com.ldtteam.domumornamentum.client.model.data.MaterialTextureData;
import com.ldtteam.domumornamentum.client.model.retexturing.TargetTextureSource;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import it.unimi.dsi.fastutil.ints.IntList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.dispatch.BlockModelRotation;
import net.minecraft.client.renderer.item.CuboidItemModelWrapper;
import net.minecraft.client.renderer.item.ItemModel;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.item.ModelRenderProperties;
import net.minecraft.client.resources.model.ModelBaker;
import net.minecraft.client.resources.model.ResolvableModel;
import net.minecraft.client.resources.model.ResolvedModel;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.sprite.TextureSlots;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

/**
 * Item model that renders the materialization of a stack in GUI/held/in-world item rendering,
 * driven by the {@code TEXTURE_DATA} data component on the stack.
 * <p>
 * The parent geometry (baked once at load time) supplies the base quads, display transforms and
 * particle icon; at render time the quads are remapped to the textures of the blocks referenced
 * by the texture data via {@link RetexturingHandler}, exactly like
 * {@link com.ldtteam.domumornamentum.client.model.block.MateriallyTexturedBlockStateModel} does for block states.
 * <p>
 * Tints follow Chisels &amp; Bits' precedent: each skin block's root item model is looked up and its Nth
 * tint source (N = the slot's original tint index) is evaluated per render, so world-tinted skins
 * (grass/leaves-style foliage) still color correctly in hand/GUI. When no level or owner is available
 * (JEI icons), vanilla's fallbacks apply; skins without a matching item tint source render with their
 * baked art colors.
 */
@OnlyIn(Dist.CLIENT)
public record MateriallyTexturedItemModel(
        QuadCollection baseQuads,
        ModelRenderProperties properties,
        Supplier<Vector3fc[]> extents
) implements ItemModel {

    private static final int WHITE = 0xFFFFFFFF;

    public static final MapCodec<Unbaked> CODEC = RecordCodecBuilder.mapCodec(instance -> instance.group(
            Identifier.CODEC.fieldOf("parent").forGetter(Unbaked::parentLocation)
    ).apply(instance, Unbaked::new));

    @Override
    public void update(final ItemStackRenderState output, final ItemStack stack, final ItemModelResolver resolver,
                       final ItemDisplayContext displayContext, @Nullable final ClientLevel level, @Nullable final ItemOwner owner, final int seed) {
        output.appendModelIdentityElement(this);

        final MaterialTextureData textureData = MaterialTextureData.readFromItemStack(stack);
        output.appendModelIdentityElement(textureData);

        // Without (meaningful) texture data the item renders exactly like a plain model of the parent geometry.
        final List<BakedQuad> quads = textureData.isEmpty()
                ? baseQuads.getAll()
                : RetexturingHandler.retexturedQuads(baseQuads, textureData);

        final ItemStackRenderState.LayerRenderState layer = output.newLayer();

        boolean animated = false;
        for (final BakedQuad quad : quads) {
            if ((quad.materialInfo().flags() & BakedQuad.FLAG_ANIMATED) != 0) {
                animated = true;
                break;
            }
        }

        if (!textureData.isEmpty()) {
            // One tint layer per texture slot, in the same order as RetexturingHandler.targetsFor(...) —
            // i.e. the index is exactly the tint index written into the retextured quads.
            final IntList tints = layer.tintLayers();
            for (final TargetTextureSource target : RetexturingHandler.targetsFor(textureData)) {
                final int tint = resolveItemTint(target, level, owner);
                tints.add(tint);
                output.appendModelIdentityElement(tint);
            }
        }

        if (stack.hasFoil()) {
            layer.setFoilType(ItemStackRenderState.FoilType.STANDARD);
            output.appendModelIdentityElement(ItemStackRenderState.FoilType.STANDARD);
            output.setAnimated();
        } else if (animated) {
            output.setAnimated();
        }

        // Extents are static per model instance: retexturing remaps UVs but never moves vertices.
        layer.setExtents(extents);
        properties.applyToLayer(layer, displayContext);
        layer.prepareQuadList().addAll(quads);
    }

    /**
     * Resolves the ARGB tint for one texture slot of a stack: looks up the skin block's root item model and
     * evaluates its Nth tint source (N = the slot's original tint index), mirroring Chisels &amp; Bits.
     */
    private static int resolveItemTint(final TargetTextureSource target, @Nullable final ClientLevel level, @Nullable final ItemOwner owner) {
        final ItemStack lookupStack = new ItemStack(target.targetBlockState().getBlock());
        final Identifier rootId = lookupStack.get(DataComponents.ITEM_MODEL);
        if (rootId == null) {
            return WHITE;
        }

        final ItemModel model = Minecraft.getInstance().getModelManager().getItemModel(rootId);
        if (model instanceof CuboidItemModelWrapper cuboid && target.originalTintIndex() < cuboid.tints.size()) {
            return cuboid.tints.get(target.originalTintIndex()).calculate(lookupStack, level, owner == null ? null : owner.asLivingEntity());
        }

        // No matching item tint source (world-tinted foliage, other DO materialized blocks): render with the baked art colors.
        return WHITE;
    }

    @OnlyIn(Dist.CLIENT)
    public record Unbaked(Identifier parentLocation) implements ItemModel.Unbaked {

        @Override
        public MapCodec<? extends ItemModel.Unbaked> type() {
            return CODEC;
        }

        @Override
        public void resolveDependencies(final ResolvableModel.Resolver resolver) {
            resolver.markDependency(parentLocation);
        }

        @Override
        public ItemModel bake(final ItemModel.BakingContext context, final Matrix4fc transformation) {
            final ModelBaker baker = context.blockModelBaker();
            final ResolvedModel resolvedModel = baker.getModel(parentLocation);
            final TextureSlots textureSlots = resolvedModel.getTopTextureSlots();

            final QuadCollection baseQuads = resolvedModel.bakeTopGeometry(textureSlots, baker, BlockModelRotation.IDENTITY);
            validateAtlasUsage(baseQuads.getAll());

            final ModelRenderProperties properties = ModelRenderProperties.fromResolvedModel(baker, resolvedModel, textureSlots);
            return new MateriallyTexturedItemModel(
                    baseQuads,
                    properties,
                    Suppliers.memoize(() -> CuboidItemModelWrapper.computeExtents(baseQuads.getAll()))
            );
        }

        /**
         * Copied from {@link CuboidItemModelWrapper} (private there): fails fast if the parent geometry mixes atlases.
         */
        private static void validateAtlasUsage(final List<BakedQuad> quads) {
            final Iterator<BakedQuad> iterator = quads.iterator();
            if (iterator.hasNext()) {
                final Identifier expectedAtlas = iterator.next().materialInfo().sprite().atlasLocation();

                while (iterator.hasNext()) {
                    final BakedQuad quad = iterator.next();
                    final Identifier quadAtlas = quad.materialInfo().sprite().atlasLocation();
                    if (!quadAtlas.equals(expectedAtlas)) {
                        throw new IllegalStateException("Multiple atlases used in model, expected " + expectedAtlas + ", but also got " + quadAtlas);
                    }
                }

                if (!expectedAtlas.equals(TextureAtlas.LOCATION_ITEMS) && !expectedAtlas.equals(TextureAtlas.LOCATION_BLOCKS)) {
                    throw new IllegalArgumentException("Atlas " + expectedAtlas + " can't be used for item models");
                }
            }
        }
    }
}
