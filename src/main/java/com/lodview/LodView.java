package com.lodview;

import com.lodview.client.LodSystem;
import net.minecraft.client.renderer.ShaderInstance;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;

@Mod(value = LodView.MODID, dist = Dist.CLIENT)
public final class LodView {

    public static final String MODID = "lodview";
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("TravellingWithoutMoving");

    public LodView(IEventBus modEventBus) {
        LodSystem.register(modEventBus, this);
        LOG.info("[TWM] renderer registered");
    }

    public static ShaderInstance getTerrainShader() {
        return LodSystem.terrainShader();
    }

    public static ShaderInstance getCompositeShader() {
        return LodSystem.compositeShader();
    }
}
