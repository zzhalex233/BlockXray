package com.zzhalex233.blockxray.client.render;

import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.shader.Framebuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL14;

import java.nio.IntBuffer;

/** Shares the scene color texture when possible. Only the overlay owns this depth attachment. */
final class OverlayDepthTarget {
    private final IntBuffer viewport = GLAllocation.createDirectIntBuffer(16);
    private int framebuffer;
    private int depth;
    private int copyTexture;
    private int attachedColor;
    private int width;
    private int height;
    private int destination;
    private boolean copy;

    void begin(Framebuffer scene) {
        destination = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GL11.glGetInteger(GL11.GL_VIEWPORT, viewport);
        copy = destination == 0 || destination != scene.framebufferObject || scene.framebufferTexture <= 0;
        int w = copy ? viewport.get(2) : scene.framebufferTextureWidth;
        int h = copy ? viewport.get(3) : scene.framebufferTextureHeight;
        try {
            if (width != w || height != h || framebuffer == 0) {
                release();
                width = w;
                height = h;
                framebuffer = OpenGlHelper.glGenFramebuffers();
                depth = OpenGlHelper.glGenRenderbuffers();
                int previous = GL11.glGetInteger(GL30.GL_RENDERBUFFER_BINDING);
                OpenGlHelper.glBindRenderbuffer(OpenGlHelper.GL_RENDERBUFFER, depth);
                OpenGlHelper.glRenderbufferStorage(OpenGlHelper.GL_RENDERBUFFER, GL14.GL_DEPTH_COMPONENT24, w, h);
                OpenGlHelper.glBindRenderbuffer(OpenGlHelper.GL_RENDERBUFFER, previous);
            }
            if (copy) {
                if (copyTexture == 0) {
                    copyTexture = TextureUtil.glGenTextures();
                    TextureUtil.allocateTexture(copyTexture, w, h);
                    GlStateManager.bindTexture(copyTexture);
                    GlStateManager.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                    GlStateManager.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                }
                GlStateManager.bindTexture(copyTexture);
                GL11.glCopyTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, viewport.get(0), viewport.get(1), w, h);
            }
            OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER, framebuffer);
            int color = copy ? copyTexture : scene.framebufferTexture;
            if (attachedColor != color) {
                OpenGlHelper.glFramebufferTexture2D(OpenGlHelper.GL_FRAMEBUFFER, OpenGlHelper.GL_COLOR_ATTACHMENT0,
                        GL11.GL_TEXTURE_2D, color, 0);
                OpenGlHelper.glFramebufferRenderbuffer(OpenGlHelper.GL_FRAMEBUFFER, OpenGlHelper.GL_DEPTH_ATTACHMENT,
                        OpenGlHelper.GL_RENDERBUFFER, depth);
                if (OpenGlHelper.glCheckFramebufferStatus(OpenGlHelper.GL_FRAMEBUFFER) != OpenGlHelper.GL_FRAMEBUFFER_COMPLETE) {
                    throw new IllegalStateException("Incomplete BlockXray framebuffer");
                }
                attachedColor = color;
            }
            if (copy) {
                GlStateManager.viewport(0, 0, w, h);
            }
            GlStateManager.depthMask(true);
            GlStateManager.clearDepth(1.0);
            GlStateManager.clear(GL11.GL_DEPTH_BUFFER_BIT);
        } catch (RuntimeException e) {
            restoreDestination();
            throw e;
        }
    }

    void finish() {
        restoreDestination();
        if (!copy) {
            return;
        }
        // The copy already contains the scene color and all model-specific blending.
        GlStateManager.disableDepth();
        GlStateManager.depthMask(false);
        GlStateManager.disableAlpha();
        GlStateManager.disableBlend();
        GlStateManager.disableLighting();
        GlStateManager.disableFog();
        GlStateManager.disableCull();
        GlStateManager.setActiveTexture(OpenGlHelper.lightmapTexUnit);
        GlStateManager.disableTexture2D();
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        GlStateManager.enableTexture2D();
        GlStateManager.bindTexture(copyTexture);
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.matrixMode(GL11.GL_PROJECTION);
        GlStateManager.pushMatrix();
        GlStateManager.loadIdentity();
        GlStateManager.matrixMode(GL11.GL_MODELVIEW);
        GlStateManager.pushMatrix();
        GlStateManager.loadIdentity();
        try {
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buffer = tess.getBuffer();
            buffer.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
            buffer.pos(-1, -1, 0).tex(0, 0).endVertex();
            buffer.pos(1, -1, 0).tex(1, 0).endVertex();
            buffer.pos(1, 1, 0).tex(1, 1).endVertex();
            buffer.pos(-1, 1, 0).tex(0, 1).endVertex();
            tess.draw();
        } finally {
            GlStateManager.popMatrix();
            GlStateManager.matrixMode(GL11.GL_PROJECTION);
            GlStateManager.popMatrix();
            GlStateManager.matrixMode(GL11.GL_MODELVIEW);
        }
    }

    private void restoreDestination() {
        OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER, destination);
        if (copy) {
            GlStateManager.viewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
        }
    }

    void release() {
        if (framebuffer != 0) {
            OpenGlHelper.glDeleteFramebuffers(framebuffer);
            OpenGlHelper.glDeleteRenderbuffers(depth);
        }
        if (copyTexture != 0) {
            TextureUtil.deleteTexture(copyTexture);
        }
        framebuffer = depth = copyTexture = attachedColor = 0;
    }
}

