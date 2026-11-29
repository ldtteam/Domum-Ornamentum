package com.ldtteam.domumornamentum.client.model.loader;

import com.ldtteam.domumornamentum.client.model.item.MateriallyTexturedItemModel;
import com.ldtteam.domumornamentum.util.Constants;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterItemModelsEvent;

@EventBusSubscriber(modid = Constants.MOD_ID, value = Dist.CLIENT)
public class MateriallyTexturedItemModelLoader {

    private MateriallyTexturedItemModelLoader() {
        throw new IllegalStateException("Utility class");
    }

    @SubscribeEvent
    public static void onRegisterItemModels(final RegisterItemModelsEvent event) {
        event.register(Constants.MATERIALLY_TEXTURED_ITEM_MODEL_LOADER, MateriallyTexturedItemModel.CODEC);
    }
}
