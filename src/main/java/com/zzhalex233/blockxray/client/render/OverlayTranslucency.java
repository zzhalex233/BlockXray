package com.zzhalex233.blockxray.client.render;

import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** One vertex upload per visible mesh change. Camera turns only update quad indices. */
final class OverlayTranslucency {
    private final List<byte[]> uploadedMeshes = new ArrayList<>();
    private final List<Quad> quads = new ArrayList<>();
    private final FloatBuffer matrix = GLAllocation.createDirectFloatBuffer(16);
    private VertexBuffer vertices;
    private ByteBuffer indices;
    private int indexBuffer;
    private float lastX, lastY, lastZ;

    VertexBuffer prepare(List<byte[]> meshes) {
        if (!uploadedMeshes.equals(meshes)) {
            replaceMeshes(meshes);
        }
        if (quads.isEmpty()) {
            return null;
        }
        GL11.glGetFloat(GL11.GL_MODELVIEW_MATRIX, matrix);
        // Camera translation adds the same depth to every centroid.
        float x = -matrix.get(2), y = -matrix.get(6), z = -matrix.get(10);
        if (x != lastX || y != lastY || z != lastZ) {
            for (Quad quad : quads) {
                quad.depth = quad.x * x + quad.y * y + quad.z * z;
            }
            quads.sort(Comparator.comparingDouble((Quad quad) -> quad.depth).reversed()
                    .thenComparingInt(quad -> quad.first));
            indices.clear();
            for (Quad quad : quads) {
                for (int i = 0; i < 4; i++) {
                    indices.putInt(quad.first + i);
                }
            }
            indices.flip();
            OpenGlHelper.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, indexBuffer);
            OpenGlHelper.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, indices, GL15.GL_DYNAMIC_DRAW);
            OpenGlHelper.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            lastX = x;
            lastY = y;
            lastZ = z;
        }
        return vertices;
    }

    void draw() {
        OpenGlHelper.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, indexBuffer);
        try {
            GL11.glDrawElements(GL11.GL_QUADS, quads.size() * 4, GL11.GL_UNSIGNED_INT, 0L);
        } finally {
            OpenGlHelper.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
        }
    }

    private void replaceMeshes(List<byte[]> meshes) {
        uploadedMeshes.clear();
        uploadedMeshes.addAll(meshes);
        quads.clear();
        lastX = Float.NaN;
        int bytes = 0;
        for (byte[] mesh : meshes) {
            bytes += mesh.length;
        }
        if (bytes == 0) {
            release();
            return;
        }
        int stride = DefaultVertexFormats.BLOCK.getSize();
        ByteBuffer data = GLAllocation.createDirectByteBuffer(bytes).order(ByteOrder.nativeOrder());
        for (byte[] mesh : meshes) {
            data.put(mesh);
        }
        data.flip();
        for (int offset = 0; offset < bytes; offset += 4 * stride) {
            Quad quad = new Quad(offset / stride);
            for (int i = 0; i < 4; i++) {
                int pos = offset + i * stride;
                quad.x += data.getFloat(pos) * 0.25;
                quad.y += data.getFloat(pos + 4) * 0.25;
                quad.z += data.getFloat(pos + 8) * 0.25;
            }
            quads.add(quad);
        }
        if (vertices == null) {
            vertices = new VertexBuffer(DefaultVertexFormats.BLOCK);
            indexBuffer = OpenGlHelper.glGenBuffers();
        }
        vertices.bufferData(data);
        int indexBytes = quads.size() * 4 * Integer.BYTES;
        if (indices == null || indices.capacity() < indexBytes) {
            indices = GLAllocation.createDirectByteBuffer(indexBytes);
        }
    }

    void release() {
        if (vertices != null) {
            vertices.deleteGlBuffers();
            OpenGlHelper.glDeleteBuffers(indexBuffer);
            vertices = null;
        }
        indices = null;
        uploadedMeshes.clear();
        quads.clear();
    }

    private static final class Quad {
        final int first;
        double x, y, z, depth;

        Quad(int first) {
            this.first = first;
        }
    }
}

