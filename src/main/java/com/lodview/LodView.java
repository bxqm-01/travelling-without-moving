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

    public LodView(IEventBus modEventBus) {
        LodSystem.register(modEventBus, this);
        System.out.println("[LodView] renderer registered");
    }

    public static ShaderInstance getTerrainShader() {
        return LodSystem.terrainShader();
    }

    public static ShaderInstance getTexShader() {
        return LodSystem.texShader();
    }

    public static ShaderInstance getCompositeShader() {
        return LodSystem.compositeShader();
    }
}
