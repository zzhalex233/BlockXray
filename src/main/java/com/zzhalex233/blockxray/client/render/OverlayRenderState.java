package com.zzhalex233.blockxray.client.render;

import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;

import java.nio.FloatBuffer;

/** Restore through GlStateManager so its cached state agrees with the driver. */
final class OverlayRenderState implements AutoCloseable {
    private static final FloatBuffer COLOR = GLAllocation.createDirectFloatBuffer(16);
    private final boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
    private final boolean writeDepth = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
    private final int depthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
    private final boolean alpha = GL11.glIsEnabled(GL11.GL_ALPHA_TEST);
    private final int alphaFunc = GL11.glGetInteger(GL11.GL_ALPHA_TEST_FUNC);
    private final float alphaRef = GL11.glGetFloat(GL11.GL_ALPHA_TEST_REF);
    private final boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
    private final int srcRGB = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
    private final int dstRGB = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
    private final int srcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
    private final int dstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
    private final boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
    private final boolean fog = GL11.glIsEnabled(GL11.GL_FOG);
    private final boolean lighting = GL11.glIsEnabled(GL11.GL_LIGHTING);
    private final boolean rescale = GL11.glIsEnabled(org.lwjgl.opengl.GL12.GL_RESCALE_NORMAL);
    private final int unit = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
    private final int clientUnit = GL11.glGetInteger(GL13.GL_CLIENT_ACTIVE_TEXTURE);
    private final int texture, lightmap;
    private final boolean textureEnabled, lightmapEnabled;

    OverlayRenderState() {
        GL11.glGetFloat(GL11.GL_CURRENT_COLOR, COLOR);
        GlStateManager.setActiveTexture(OpenGlHelper.lightmapTexUnit);
        lightmap = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        lightmapEnabled = GL11.glIsEnabled(GL11.GL_TEXTURE_2D);
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        texture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        textureEnabled = GL11.glIsEnabled(GL11.GL_TEXTURE_2D);
    }

    @Override
    public void close() {
        GlStateManager.depthMask(writeDepth);
        GlStateManager.depthFunc(depthFunc);
        if (depth) GlStateManager.enableDepth(); else GlStateManager.disableDepth();
        GlStateManager.alphaFunc(alphaFunc, alphaRef);
        if (alpha) GlStateManager.enableAlpha(); else GlStateManager.disableAlpha();
        GlStateManager.tryBlendFuncSeparate(srcRGB, dstRGB, srcAlpha, dstAlpha);
        if (blend) GlStateManager.enableBlend(); else GlStateManager.disableBlend();
        if (cull) GlStateManager.enableCull(); else GlStateManager.disableCull();
        if (fog) GlStateManager.enableFog(); else GlStateManager.disableFog();
        if (lighting) GlStateManager.enableLighting(); else GlStateManager.disableLighting();
        if (rescale) GlStateManager.enableRescaleNormal(); else GlStateManager.disableRescaleNormal();
        GlStateManager.setActiveTexture(OpenGlHelper.lightmapTexUnit);
        GlStateManager.bindTexture(lightmap);
        if (lightmapEnabled) GlStateManager.enableTexture2D(); else GlStateManager.disableTexture2D();
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        GlStateManager.bindTexture(texture);
        if (textureEnabled) GlStateManager.enableTexture2D(); else GlStateManager.disableTexture2D();
        GlStateManager.setActiveTexture(unit);
        OpenGlHelper.setClientActiveTexture(clientUnit);
        GlStateManager.resetColor();
        GlStateManager.color(COLOR.get(0), COLOR.get(1), COLOR.get(2), COLOR.get(3));
    }
}

