package com.zzhalex233.blockxray.client.render;

import com.zzhalex233.blockxray.BlockXray;
import com.zzhalex233.blockxray.common.item.ItemProspector;
import com.zzhalex233.blockxray.common.util.BlockTargets;
import com.zzhalex233.blockxray.common.util.OreDictionaryBlocks;
import com.zzhalex233.blockxray.common.util.ProspectorMatcher;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexBuffer;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumBlockRenderType;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.SoundEvent;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.IWorldEventListener;
import net.minecraft.world.World;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.MinecraftForgeClient;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.client.event.TextureStitchEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.GL11;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

@SideOnly(Side.CLIENT)
public enum ProspectorXrayRenderer {
    INSTANCE;

    private static final int SCAN_CENTER_STEP_BLOCKS = 4;
    private static final int SNAPSHOT_SECTIONS_PER_FRAME = 2;
    private static final int MAX_PENDING_SECTION_TASKS = 6;
    private static final int SCAN_RESULT_APPLY_BUDGET = 768;
    private static final int GROUP_SIZE_BITS = 2;
    private static final long REBUILD_BUDGET_NANOS = 2_000_000L;
    private static final int ACTIVE_RENDER_STEP_BLOCKS = 2;
    private static final double ACTIVE_RENDER_LOOK_DOT = 0.996194698D;
    private static final double ACTIVE_RENDER_CONE_COS = -1.0D;
    private static final double ACTIVE_RENDER_NEAR_RADIUS_SQ = 256.0D;
    private static final int BLOCK_VERTEX_STRIDE = 28;
    private static final int BLOCK_VERTEX_COLOR_OFFSET = 12;
    private static final int BLOCK_VERTEX_UV_OFFSET = 16;
    private static final int BLOCK_VERTEX_LIGHTMAP_OFFSET = 24;
    private static final int FULL_BRIGHT = 0x00F000F0;
    private static final long SNAPSHOT_TIME_BUDGET_NANOS = 1_000_000L;
    private static final long EMPTY_RESCAN_INTERVAL_MILLIS = 1200L;
    private static final long REFRESH_INTERVAL_MILLIS = 5000L;

    private final ProspectorOverlaySet<TrackedOre> oreBlocks = new ProspectorOverlaySet<>();
    private final Map<Long, RenderGroup> renderGroups = new HashMap<>();
    private final List<RenderGroup> visibleGroups = new ArrayList<>();
    private final OverlayBlockAccess overlayBlockAccess = new OverlayBlockAccess();
    private final Set<String> lastSelectedOres = new LinkedHashSet<>();
    private final ClientWorldListener worldListener = new ClientWorldListener();
    private final ExecutorService scanExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "BlockXray Prospector Scan");
        thread.setDaemon(true);
        return thread;
    });
    private final ConcurrentLinkedQueue<ScanBatch> pendingScanBatches = new ConcurrentLinkedQueue<>();
    private ProspectorMatcher oreMatcher = OreDictionaryBlocks.matcher(lastSelectedOres);
    private AsyncScanJob scanJob;
    private ScanBatch activeScanBatch;
    private long lastScanFinishedTime;
    private BlockPos lastPlayerPos = BlockPos.ORIGIN;
    private BlockPos currentPlayerPos = BlockPos.ORIGIN;
    private int lastPrunedChunkX = Integer.MIN_VALUE;
    private int lastPrunedChunkZ = Integer.MIN_VALUE;
    private int lastPrunedRange = Integer.MIN_VALUE;
    private int lastRange = -1;
    private final OverlayDepthTarget depthTarget = new OverlayDepthTarget();
    private final OverlayTranslucency transparency = new OverlayTranslucency();
    private final List<byte[]> translucentMeshes = new ArrayList<>();
    private final List<RenderGroup> dirtyVisible = new ArrayList<>();
    private final Set<String> reportedFailures = new HashSet<>();
    private final BufferBuilder blockScratch = new BufferBuilder(2048);
    private ByteBuffer layerScratch = GLAllocation.createDirectByteBuffer(65536);
    private World lastWorld;
    private boolean hasSettings;
    private boolean lastBlockProspector;
    private ItemProspector settingsItem;
    private NBTTagCompound settingsTag;
    private Set<String> heldTargets = Collections.emptySet();
    private boolean activeRenderShapeValid;
    private int activeRenderGroupCount;
    private int lastActiveRenderX = Integer.MIN_VALUE;
    private int lastActiveRenderZ = Integer.MIN_VALUE;
    private int lastActiveRenderRange = Integer.MIN_VALUE;
    private double lastActiveRenderPlayerX;
    private double lastActiveRenderPlayerZ;
    private double lastActiveRenderLookX;
    private double lastActiveRenderLookZ = 1.0D;
    private long activeRenderGeneration;
    private volatile int scanGeneration;

    @SubscribeEvent
    public void onRenderWorldLast(RenderWorldLastEvent event) {
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.world == null || minecraft.player == null || minecraft.getRenderViewEntity() == null) {
            clearCache();
            return;
        }

        if (minecraft.world != lastWorld) {
            attachWorld(minecraft.world);
        }

        ItemStack stack = findHeldProspector(minecraft.player);
        if (stack.isEmpty()) {
            suspendCachedState(minecraft.player);
            return;
        }

        long now = System.currentTimeMillis();
        ItemProspector prospector = (ItemProspector) stack.getItem();
        NBTTagCompound tag = stack.getTagCompound();
        if (settingsItem != prospector || !Objects.equals(settingsTag, tag)) {
            settingsItem = prospector;
            settingsTag = tag == null ? null : tag.copy();
            heldTargets = prospector.getSelectedTargets(stack);
        }
        Set<String> selectedOres = heldTargets;
        if (selectedOres.isEmpty()) {
            suspendCachedState(minecraft.player);
            return;
        }

        int range = ItemProspector.getRange(stack);
        BlockPos playerPos = getPlayerOnPos(minecraft.player);
        currentPlayerPos = playerPos;
        applySettings(minecraft.world, playerPos, range, selectedOres, prospector.isBlockProspector());
        pruneOutsideCurrentChunkRange(playerPos, range);
        if (shouldStartScan(playerPos, now)) {
            startScan(minecraft.world, playerPos, range);
        }

        pumpScanJob(minecraft.world);
        applyScanResults(minecraft.world);
        Vec3d view = minecraft.player.getLook(event.getPartialTicks());
        refreshActiveRenderGroups(minecraft.player.posX, minecraft.player.posZ, view, range);

        if (activeRenderGroupCount > 0) {
            drawXRayOreBlocks(event);
        }
    }

    private void attachWorld(World world) {
        detachWorld();
        lastWorld = world;
        lastWorld.addEventListener(worldListener);
        clearRenderedBlocks();
        hasSettings = false;
        scanJob = null;
        lastRange = -1;
        lastScanFinishedTime = 0L;
    }

    private void detachWorld() {
        if (lastWorld != null) {
            lastWorld.removeEventListener(worldListener);
        }
        lastWorld = null;
        overlayBlockAccess.setWorld(null);
    }

    private void applySettings(World world, BlockPos playerPos, int range, Set<String> selectedOres, boolean blockProspector) {
        boolean selectedChanged = !selectedOres.equals(lastSelectedOres);
        boolean rangeChanged = range != lastRange;
        boolean modeChanged = blockProspector != lastBlockProspector;
        if (hasSettings && !selectedChanged && !rangeChanged && !modeChanged) {
            return;
        }

        lastSelectedOres.clear();
        lastSelectedOres.addAll(selectedOres);
        lastBlockProspector = blockProspector;
        oreMatcher = blockProspector ? BlockTargets.matcher(selectedOres) : OreDictionaryBlocks.matcher(selectedOres);
        lastRange = range;
        hasSettings = true;
        activeRenderShapeValid = false;

        if (oreMatcher.isEmpty()) {
            clearRenderedBlocks();
            scanJob = null;
            return;
        }

        boolean removed = false;
        if (modeChanged) {
            clearRenderedBlocks();
        } else if (selectedChanged) {
            removed |= oreBlocks.retainSelected(lastSelectedOres, this::removeEntry);
        }
        if (rangeChanged) {
            removed |= oreBlocks.pruneOutsideBlocks(playerPos.getX(), playerPos.getZ(), rangeBlocks(range), this::removeEntry);
        }
        if (removed) {
            removeEmptyGroups();
        }
        startScan(world, playerPos, range);
    }

    private void pruneOutsideCurrentChunkRange(BlockPos playerPos, int range) {
        int centerX = Math.floorDiv(playerPos.getX(), SCAN_CENTER_STEP_BLOCKS);
        int centerZ = Math.floorDiv(playerPos.getZ(), SCAN_CENTER_STEP_BLOCKS);
        if (centerX == lastPrunedChunkX && centerZ == lastPrunedChunkZ && range == lastPrunedRange) {
            return;
        }
        lastPrunedChunkX = centerX;
        lastPrunedChunkZ = centerZ;
        lastPrunedRange = range;
        if (oreBlocks.isEmpty()) {
            return;
        }
        boolean removed = oreBlocks.pruneOutsideBlocks(playerPos.getX(), playerPos.getZ(), rangeBlocks(range), this::removeEntry);
        if (removed) {
            removeEmptyGroups();
        }
    }

    private boolean shouldStartScan(BlockPos playerPos, long now) {
        if (Math.abs(playerPos.getX() - lastPlayerPos.getX()) >= SCAN_CENTER_STEP_BLOCKS
                || Math.abs(playerPos.getZ() - lastPlayerPos.getZ()) >= SCAN_CENTER_STEP_BLOCKS) {
            return true;
        }
        if (scanJob != null || hasPendingScanResults()) {
            return false;
        }
        long interval = oreBlocks.isEmpty() ? EMPTY_RESCAN_INTERVAL_MILLIS : REFRESH_INTERVAL_MILLIS;
        return now - lastScanFinishedTime >= interval;
    }

    private boolean hasPendingScanResults() {
        return activeScanBatch != null && !activeScanBatch.isDone() || !pendingScanBatches.isEmpty();
    }

    private void startScan(World world, BlockPos center, int range) {
        lastPlayerPos = center;
        if (oreMatcher.isEmpty()) {
            scanJob = null;
            pendingScanBatches.clear();
            activeScanBatch = null;
            clearRenderedBlocks();
            return;
        }
        scanJob = new AsyncScanJob(world, center, range, oreMatcher, ++scanGeneration);
        pendingScanBatches.clear();
        activeScanBatch = null;
    }

    private void pumpScanJob(World world) {
        if (scanJob == null) {
            return;
        }
        if (scanJob.cancelled()) {
            scanJob = null;
            return;
        }
        if (scanJob.pump(world)) {
            lastScanFinishedTime = System.currentTimeMillis();
            scanJob = null;
        }
    }

    private void applyScanResults(World world) {
        int applied = 0;
        while (applied < SCAN_RESULT_APPLY_BUDGET) {
            if (activeScanBatch == null || activeScanBatch.isDone()) {
                activeScanBatch = pendingScanBatches.poll();
                if (activeScanBatch == null) {
                    return;
                }
                if (activeScanBatch.generation != scanGeneration) {
                    activeScanBatch = null;
                    continue;
                }
            }
            applied += activeScanBatch.apply(world, SCAN_RESULT_APPLY_BUDGET - applied);
        }
    }

    private boolean addOrUpdateOre(int x, int y, int z, IBlockState state, Set<String> oreNames) {
        if (oreNames.isEmpty()) {
            return removeOre(x, y, z);
        }

        TrackedOre existing = oreBlocks.get(x, y, z);
        if (existing != null) {
            if (!existing.state.equals(state) || !existing.oreNames.equals(oreNames)) {
                existing.update(state, oreNames);
                markEntryAndNeighborGroupsDirty(existing);
                return true;
            }
            return false;
        }

        return addNewOre(new TrackedOre(x, y, z, state, oreNames));
    }

    private boolean addOrUpdateVisibleOre(World world, int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        if (!world.isBlockLoaded(pos, false)) {
            return removeOre(x, y, z);
        }
        IBlockState state = world.getBlockState(pos);
        Set<String> oreNames = matchingNames(world, pos, state);
        if (oreNames.isEmpty() || !hasVisibleMatchedFace(world, pos, state)) {
            return removeOre(x, y, z);
        }
        boolean changed = addOrUpdateOre(x, y, z, state, oreNames);
        if (!changed && state.getBlock().hasTileEntity(state)) {
            TrackedOre tracked = oreBlocks.get(x, y, z);
            if (tracked.bakedTile != world.getTileEntity(pos)) {
                markEntryDirty(tracked);
            }
        }
        return changed;
    }

    private boolean hasVisibleMatchedFace(World world, BlockPos pos, IBlockState state) {
        if (!canEnclose(state)) {
            return true;
        }
        for (EnumFacing face : EnumFacing.values()) {
            BlockPos neighbor = pos.offset(face);
            IBlockState adjacent = world.getBlockState(neighbor);
            if (!canEnclose(adjacent) || !matches(world, neighbor, adjacent)) {
                return true;
            }
        }
        return false;
    }

    private static boolean canEnclose(IBlockState state) {
        return state.isFullCube() && state.isOpaqueCube();
    }

    private boolean matches(World world, BlockPos pos, IBlockState state) {
        return oreMatcher.matches(state, matcherMeta(world, pos, state));
    }

    private Set<String> matchingNames(World world, BlockPos pos, IBlockState state) {
        return oreMatcher.matchingNames(state, matcherMeta(world, pos, state));
    }

    private int matcherMeta(World world, BlockPos pos, IBlockState state) {
        return oreMatcher.requiresWorldMeta(state) ? BlockTargets.scanMeta(world, pos, state) : ProspectorMatcher.UNKNOWN_META;
    }

    private boolean addNewOre(TrackedOre ore) {
        oreBlocks.put(ore);
        groupFor(ore.x, ore.y, ore.z).add(ore);
        markNeighborGroupsDirty(ore.x, ore.y, ore.z);
        activateOreForCurrentShape(ore);
        return true;
    }

    private boolean removeOre(int x, int y, int z) {
        TrackedOre removed = oreBlocks.remove(x, y, z);
        if (removed == null) {
            return false;
        }
        removeEntry(removed);
        return true;
    }

    private void handleBlockUpdate(World world, BlockPos pos, IBlockState oldState, IBlockState newState) {
        if (world != lastWorld || !hasSettings || oreMatcher.isEmpty()) {
            return;
        }

        refreshVisibleOreAt(world, pos);
        markPositionUrgent(pos.getX(), pos.getY(), pos.getZ());
        for (EnumFacing face : EnumFacing.values()) {
            BlockPos neighbor = pos.offset(face);
            refreshVisibleOreAt(world, neighbor);
            markPositionUrgent(neighbor.getX(), neighbor.getY(), neighbor.getZ());
        }
        markNeighborGroupsDirty(pos.getX(), pos.getY(), pos.getZ());
    }

    private boolean refreshVisibleOreAt(World world, BlockPos pos) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        return isOutsideLastRange(x, y, z) ? removeOre(x, y, z) : addOrUpdateVisibleOre(world, x, y, z);
    }

    private void handleRenderRangeUpdate(int x1, int y1, int z1, int x2, int y2, int z2) {
        if (!hasSettings || oreMatcher.isEmpty()) {
            return;
        }

        int minX = Math.min(x1, x2);
        int minY = Math.min(y1, y2);
        int minZ = Math.min(z1, z2);
        int maxX = Math.max(x1, x2);
        int maxY = Math.max(y1, y2);
        int maxZ = Math.max(z1, z2);
        for (TrackedOre ore : oreBlocks.values()) {
            if (ore.x >= minX - 1 && ore.x <= maxX + 1
                    && ore.y >= minY - 1 && ore.y <= maxY + 1
                    && ore.z >= minZ - 1 && ore.z <= maxZ + 1) {
                markEntryDirty(ore);
            }
        }
    }

    private boolean isOutsideLastRange(int x, int y, int z) {
        return lastRange > 0
                && (Math.abs(x - currentPlayerPos.getX()) > rangeBlocks(lastRange)
                || Math.abs(z - currentPlayerPos.getZ()) > rangeBlocks(lastRange));
    }

    private void drawXRayOreBlocks(RenderWorldLastEvent event) {
        Minecraft minecraft = Minecraft.getMinecraft();
        Entity viewer = minecraft.getRenderViewEntity();
        World world = minecraft.world;
        if (viewer == null || world == null) {
            return;
        }

        double viewerX = viewer.lastTickPosX + (viewer.posX - viewer.lastTickPosX) * event.getPartialTicks();
        double viewerY = viewer.lastTickPosY + (viewer.posY - viewer.lastTickPosY) * event.getPartialTicks();
        double viewerZ = viewer.lastTickPosZ + (viewer.posZ - viewer.lastTickPosZ) * event.getPartialTicks();
        ICamera camera = new Frustum();
        camera.setPosition(viewerX, viewerY, viewerZ);
        if (!OpenGlHelper.framebufferSupported) {
            if (reportedFailures.add("framebuffer")) {
                BlockXray.LOGGER.warn("BlockXray rendering requires framebuffer object support.");
            }
            return;
        }

        overlayBlockAccess.setWorld(world);
        visibleGroups.clear();
        dirtyVisible.clear();
        for (RenderGroup group : renderGroups.values()) {
            if (!group.active || !camera.isBoundingBoxInFrustum(group.bounds)) {
                continue;
            }
            visibleGroups.add(group);
            if (group.dirty) {
                double dx = (group.bounds.minX + group.bounds.maxX) * 0.5 - viewerX;
                double dy = (group.bounds.minY + group.bounds.maxY) * 0.5 - viewerY;
                double dz = (group.bounds.minZ + group.bounds.maxZ) * 0.5 - viewerZ;
                group.distanceSq = dx * dx + dy * dy + dz * dz;
                dirtyVisible.add(group);
            }
        }
        if (!dirtyVisible.isEmpty()) {
            dirtyVisible.sort(Comparator.comparing((RenderGroup g) -> !g.urgentDirty)
                    .thenComparingDouble(g -> g.distanceSq));
            long deadline = System.nanoTime() + REBUILD_BUDGET_NANOS;
            for (RenderGroup group : dirtyVisible) {
                group.rebuild(minecraft, world);
                if (System.nanoTime() >= deadline) {
                    break;
                }
            }
        }
        visibleGroups.removeIf(group -> !group.hasGeometry());
        if (visibleGroups.isEmpty()) {
            return;
        }

        float brightnessX = OpenGlHelper.lastBrightnessX;
        float brightnessY = OpenGlHelper.lastBrightnessY;
        int previousPass = MinecraftForgeClient.getRenderPass();
        try (OverlayRenderState ignored = new OverlayRenderState()) {
            GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
            depthTarget.begin(minecraft.getFramebuffer());
            GlStateManager.pushMatrix();
            try {
                GlStateManager.translate(-viewerX, -viewerY, -viewerZ);
                GlStateManager.disableFog();
                prepareMaterial(false);
                bindAtlas(minecraft);
                enableBlockVboClientState();
                try {
                    for (RenderGroup group : visibleGroups) {
                        for (VertexBuffer vbo : group.buffers.values()) {
                            drawBlockVbo(vbo);
                        }
                    }
                } finally {
                    disableBlockVboClientState();
                }

                renderTiles(world, event.getPartialTicks(), 0);
                translucentMeshes.clear();
                for (RenderGroup group : visibleGroups) {
                    if (group.translucent != null) {
                        translucentMeshes.add(group.translucent);
                    }
                }
                VertexBuffer translucent = transparency.prepare(translucentMeshes);
                if (translucent != null) {
                    prepareMaterial(true);
                    bindAtlas(minecraft);
                    enableBlockVboClientState();
                    try {
                        bindBlockVbo(translucent);
                        transparency.draw();
                    } finally {
                        translucent.unbindBuffer();
                        disableBlockVboClientState();
                    }
                }
                renderTiles(world, event.getPartialTicks(), 1);
            } finally {
                ForgeHooksClient.setRenderPass(previousPass);
                OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, brightnessX, brightnessY);
                GlStateManager.popMatrix();
                depthTarget.finish();
            }
        }
    }

    private static void bindAtlas(Minecraft minecraft) {
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        minecraft.getTextureManager().bindTexture(TextureMap.LOCATION_BLOCKS_TEXTURE);
    }

    private static void prepareMaterial(boolean translucent) {
        GlStateManager.enableDepth();
        GlStateManager.depthFunc(GL11.GL_LEQUAL);
        GlStateManager.depthMask(!translucent);
        GlStateManager.enableCull();
        GlStateManager.enableAlpha();
        GlStateManager.alphaFunc(GL11.GL_GREATER, translucent ? 0.0F : 0.1F);
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        GlStateManager.enableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.color(1, 1, 1, 1);
        if (translucent) {
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
        } else {
            GlStateManager.disableBlend();
        }
    }

    private void renderTiles(World world, float partialTicks, int pass) {
        ForgeHooksClient.setRenderPass(pass);
        for (RenderGroup group : visibleGroups) {
            for (BlockPos pos : group.tiles) {
                TileEntity tile = world.getTileEntity(pos);
                if (tile == null || tile.isInvalid() || !tile.shouldRenderInPass(pass)) {
                    continue;
                }
                prepareMaterial(pass != 0);
                OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
                GlStateManager.pushMatrix();
                try {
                    TileEntityRendererDispatcher.instance.render(tile, pos.getX(), pos.getY(), pos.getZ(), partialTicks, -1, 1.0F);
                } catch (RuntimeException failure) {
                    reportFailure("TESR", world.getBlockState(pos), pos, failure);
                } finally {
                    GlStateManager.popMatrix();
                }
            }
        }
    }

    private void reportFailure(String stage, IBlockState state, BlockPos pos, RuntimeException failure) {
        String key = stage + " " + state.getBlock().getRegistryName();
        if (reportedFailures.add(key)) {
            BlockXray.LOGGER.warn("Overlay failed for {} at {}", key, pos, failure);
        }
    }

    // Model state (connections, multipart properties, tile data) sees the real world.
    // Face culling and AO see the selected blocks, allowing buried surfaces to draw.
    private void appendBlock(BlockRendererDispatcher dispatcher, World world, TrackedOre ore) {
        IBlockState state = ore.state;
        blockScratch.begin(GL11.GL_QUADS, DefaultVertexFormats.BLOCK);
        try {
            if (state.getRenderType() == EnumBlockRenderType.MODEL) {
                IBlockState actual = state.getActualState(world, ore.pos);
                IBakedModel model = dispatcher.getModelForState(actual);
                IBlockState extended = actual.getBlock().getExtendedState(actual, world, ore.pos);
                dispatcher.getBlockModelRenderer().renderModel(overlayBlockAccess, model, extended, ore.pos,
                        blockScratch, true, MathHelper.getPositionRandom(ore.pos));
            } else {
                dispatcher.renderBlock(state, ore.pos, overlayBlockAccess, blockScratch);
            }
        } catch (RuntimeException failure) {
            reportFailure("mesh", state, ore.pos, failure);
            return;
        } finally {
            blockScratch.finishDrawing();
        }
        if (blockScratch.getVertexCount() == 0 || blockScratch.getVertexCount() % 4 != 0) {
            return;
        }
        ByteBuffer vertices = blockScratch.getByteBuffer();
        if (layerScratch.remaining() < vertices.remaining()) {
            ByteBuffer larger = GLAllocation.createDirectByteBuffer(Math.max(layerScratch.capacity() * 2,
                    layerScratch.position() + vertices.remaining()));
            layerScratch.flip();
            larger.put(layerScratch);
            layerScratch = larger;
        }
        layerScratch.put(vertices);
    }

    private void enableBlockVboClientState() {
        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
        GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
    }

    private void disableBlockVboClientState() {
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
        GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);

        GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
        GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
    }

    private void drawBlockVbo(VertexBuffer vbo) {
        bindBlockVbo(vbo);
        vbo.drawArrays(GL11.GL_QUADS);
        vbo.unbindBuffer();
    }

    private void bindBlockVbo(VertexBuffer vbo) {
        vbo.bindBuffer();
        GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, BLOCK_VERTEX_STRIDE, 0);
        GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, BLOCK_VERTEX_STRIDE, BLOCK_VERTEX_COLOR_OFFSET);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GlStateManager.glTexCoordPointer(2, GL11.GL_FLOAT, BLOCK_VERTEX_STRIDE, BLOCK_VERTEX_UV_OFFSET);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
        GlStateManager.glTexCoordPointer(2, GL11.GL_SHORT, BLOCK_VERTEX_STRIDE, BLOCK_VERTEX_LIGHTMAP_OFFSET);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
    }

    private RenderGroup groupFor(int x, int y, int z) {
        long key = groupKey(x, y, z);
        RenderGroup group = renderGroups.get(key);
        if (group == null) {
            group = new RenderGroup(key);
            renderGroups.put(key, group);
        }
        return group;
    }

    private void markEntryAndNeighborGroupsDirty(TrackedOre ore) {
        markEntryDirty(ore);
        markNeighborGroupsDirty(ore.x, ore.y, ore.z);
    }

    private void markEntryDirty(TrackedOre ore) {
        RenderGroup group = renderGroups.get(groupKey(ore.x, ore.y, ore.z));
        if (group != null) {
            group.dirty = true;
        }
    }

    private void markNeighborGroupsDirty(int x, int y, int z) {
        // Vertex AO samples the full one-block neighborhood, including group corners.
        for (int gx = (x - 1) >> GROUP_SIZE_BITS; gx <= (x + 1) >> GROUP_SIZE_BITS; gx++) {
            for (int gy = (y - 1) >> GROUP_SIZE_BITS; gy <= (y + 1) >> GROUP_SIZE_BITS; gy++) {
                for (int gz = (z - 1) >> GROUP_SIZE_BITS; gz <= (z + 1) >> GROUP_SIZE_BITS; gz++) {
                    RenderGroup group = renderGroups.get(groupKey(gx << GROUP_SIZE_BITS, gy << GROUP_SIZE_BITS, gz << GROUP_SIZE_BITS));
                    if (group != null) {
                        group.dirty = true;
                    }
                }
            }
        }
    }

    private void markPositionUrgent(int x, int y, int z) {
        RenderGroup group = renderGroups.get(groupKey(x, y, z));
        if (group != null) {
            group.dirty = true;
            group.urgentDirty = true;
        }
    }

    private void removeEntry(TrackedOre entry) {
        removeFromRenderGroup(entry);
        markNeighborGroupsDirty(entry.x, entry.y, entry.z);
    }

    private void removeFromRenderGroup(TrackedOre entry) {
        RenderGroup group = renderGroups.get(groupKey(entry.x, entry.y, entry.z));
        if (group == null) {
            return;
        }
        group.remove(entry);
        if (group.isEmpty()) {
            if (group.active && activeRenderGroupCount > 0) {
                activeRenderGroupCount--;
            }
            group.delete();
            renderGroups.remove(group.key);
        }
    }

    private void removeEmptyGroups() {
        Iterator<RenderGroup> iterator = renderGroups.values().iterator();
        while (iterator.hasNext()) {
            RenderGroup group = iterator.next();
            if (group.isEmpty()) {
                group.delete();
                iterator.remove();
            }
        }
    }

    private void refreshActiveRenderGroups(double playerX, double playerZ, Vec3d view, int range) {
        if (oreBlocks.isEmpty()) {
            deactivateAllRenderGroups();
            return;
        }

        double lookX = view.x;
        double lookZ = view.z;
        double lookLength = Math.sqrt(lookX * lookX + lookZ * lookZ);
        if (lookLength < 1.0E-4D) {
            lookX = lastActiveRenderLookX;
            lookZ = lastActiveRenderLookZ;
        } else {
            lookX /= lookLength;
            lookZ /= lookLength;
        }

        int centerX = Math.floorDiv((int) Math.floor(playerX), ACTIVE_RENDER_STEP_BLOCKS);
        int centerZ = Math.floorDiv((int) Math.floor(playerZ), ACTIVE_RENDER_STEP_BLOCKS);
        double lookDot = lookX * lastActiveRenderLookX + lookZ * lastActiveRenderLookZ;
        if (activeRenderShapeValid
                && centerX == lastActiveRenderX
                && centerZ == lastActiveRenderZ
                && range == lastActiveRenderRange
                && lookDot >= ACTIVE_RENDER_LOOK_DOT) {
            return;
        }

        lastActiveRenderX = centerX;
        lastActiveRenderZ = centerZ;
        lastActiveRenderRange = range;
        lastActiveRenderPlayerX = playerX;
        lastActiveRenderPlayerZ = playerZ;
        lastActiveRenderLookX = lookX;
        lastActiveRenderLookZ = lookZ;
        activeRenderShapeValid = true;

        long generation = ++activeRenderGeneration;
        double radius = rangeBlocks(range);
        double radiusSq = radius * radius;
        for (TrackedOre ore : oreBlocks.values()) {
            if (intersectsActiveRenderCone(ore.bounds, playerX, playerZ, lookX, lookZ, radiusSq)) {
                RenderGroup group = renderGroups.get(groupKey(ore.x, ore.y, ore.z));
                if (group != null) {
                    group.activeGeneration = generation;
                }
            }
        }

        int activeCount = 0;
        for (RenderGroup group : renderGroups.values()) {
            if (group.setActive(group.activeGeneration == generation)) {
                activeCount++;
            }
        }
        activeRenderGroupCount = activeCount;
    }

    private void activateOreForCurrentShape(TrackedOre ore) {
        if (!activeRenderShapeValid || lastActiveRenderRange <= 0) {
            return;
        }
        double radius = rangeBlocks(lastActiveRenderRange);
        if (!intersectsActiveRenderCone(ore.bounds, lastActiveRenderPlayerX, lastActiveRenderPlayerZ, lastActiveRenderLookX, lastActiveRenderLookZ, radius * radius)) {
            return;
        }
        RenderGroup group = renderGroups.get(groupKey(ore.x, ore.y, ore.z));
        if (group != null) {
            group.activeGeneration = activeRenderGeneration;
            if (!group.active) {
                activeRenderGroupCount++;
            }
            group.setActive(true);
        }
    }

    private void deactivateAllRenderGroups() {
        for (RenderGroup group : renderGroups.values()) {
            group.setActive(false);
        }
        activeRenderGroupCount = 0;
        activeRenderShapeValid = false;
    }

    private static boolean intersectsActiveRenderCone(AxisAlignedBB box, double playerX, double playerZ, double lookX, double lookZ, double radiusSq) {
        double closestX = clamp(playerX, box.minX, box.maxX);
        double closestZ = clamp(playerZ, box.minZ, box.maxZ);
        if (distanceSq2D(playerX, playerZ, closestX, closestZ) > radiusSq) {
            return false;
        }
        return pointInActiveRenderCone(closestX, closestZ, playerX, playerZ, lookX, lookZ, radiusSq)
                || pointInActiveRenderCone((box.minX + box.maxX) * 0.5D, (box.minZ + box.maxZ) * 0.5D, playerX, playerZ, lookX, lookZ, radiusSq)
                || pointInActiveRenderCone(box.minX, box.minZ, playerX, playerZ, lookX, lookZ, radiusSq)
                || pointInActiveRenderCone(box.minX, box.maxZ, playerX, playerZ, lookX, lookZ, radiusSq)
                || pointInActiveRenderCone(box.maxX, box.minZ, playerX, playerZ, lookX, lookZ, radiusSq)
                || pointInActiveRenderCone(box.maxX, box.maxZ, playerX, playerZ, lookX, lookZ, radiusSq);
    }

    private static boolean pointInActiveRenderCone(double x, double z, double playerX, double playerZ, double lookX, double lookZ, double radiusSq) {
        double dx = x - playerX;
        double dz = z - playerZ;
        double distanceSq = dx * dx + dz * dz;
        if (distanceSq > radiusSq) {
            return false;
        }
        if (distanceSq <= ACTIVE_RENDER_NEAR_RADIUS_SQ) {
            return true;
        }
        return (dx * lookX + dz * lookZ) / Math.sqrt(distanceSq) >= ACTIVE_RENDER_CONE_COS;
    }

    private static double distanceSq2D(double ax, double az, double bx, double bz) {
        double dx = ax - bx;
        double dz = az - bz;
        return dx * dx + dz * dz;
    }

    private static double clamp(double value, double min, double max) {
        return value < min ? min : value > max ? max : value;
    }

    private void clearActiveState() {
        if (!hasSettings && oreBlocks.isEmpty() && renderGroups.isEmpty() && scanJob == null) {
            return;
        }
        clearRenderedBlocks();
        settingsItem = null;
        settingsTag = null;
        heldTargets = Collections.emptySet();
        lastSelectedOres.clear();
        oreMatcher = OreDictionaryBlocks.matcher(lastSelectedOres);
        scanJob = null;
        activeScanBatch = null;
        pendingScanBatches.clear();
        scanGeneration++;
        lastRange = -1;
        lastBlockProspector = false;
        currentPlayerPos = BlockPos.ORIGIN;
        lastPrunedChunkX = Integer.MIN_VALUE;
        lastPrunedChunkZ = Integer.MIN_VALUE;
        lastPrunedRange = Integer.MIN_VALUE;
        hasSettings = false;
        lastScanFinishedTime = 0L;
    }

    private void suspendCachedState(EntityPlayer player) {
        if (!hasSettings) {
            return;
        }
        currentPlayerPos = getPlayerOnPos(player);
        if (lastRange > 0) {
            pruneOutsideCurrentChunkRange(currentPlayerPos, lastRange);
        }
        if (!oreBlocks.isEmpty()) {
            lastScanFinishedTime = System.currentTimeMillis();
        }
    }

    private void clearRenderedBlocks() {
        oreBlocks.clear();
        for (RenderGroup group : renderGroups.values()) {
            group.delete();
        }
        renderGroups.clear();
        transparency.release();
        depthTarget.release();
        translucentMeshes.clear();
        dirtyVisible.clear();
        visibleGroups.clear();
        activeRenderGroupCount = 0;
        activeRenderShapeValid = false;
        lastPrunedChunkX = Integer.MIN_VALUE;
        lastPrunedChunkZ = Integer.MIN_VALUE;
        lastPrunedRange = Integer.MIN_VALUE;
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) {
        if (event.getWorld().isRemote && event.getWorld() == lastWorld) {
            clearCache();
        }
    }

    @SubscribeEvent
    public void onAtlasReload(TextureStitchEvent.Post event) {
        clearActiveState();
        reportedFailures.clear();
    }

    private void clearCache() {
        clearActiveState();
        detachWorld();
    }

    private static ItemStack findHeldProspector(EntityPlayer player) {
        ItemStack main = player.getHeldItemMainhand();
        if (main.getItem() instanceof ItemProspector) {
            return main;
        }

        ItemStack off = player.getHeldItemOffhand();
        return off.getItem() instanceof ItemProspector ? off : ItemStack.EMPTY;
    }

    private static BlockPos getPlayerOnPos(EntityPlayer player) {
        return new BlockPos(player.posX, player.posY - 0.2D, player.posZ);
    }

    private static long distanceSq(BlockPos center, int x, int y, int z) {
        return ProspectorOverlaySet.distanceSq(center.getX(), center.getY(), center.getZ(), x, y, z);
    }

    private static long groupKey(int x, int y, int z) {
        return ProspectorOverlaySet.key(x >> GROUP_SIZE_BITS, y >> GROUP_SIZE_BITS, z >> GROUP_SIZE_BITS);
    }

    private static int rangeBlocks(int chunkRange) {
        return chunkRange << 4;
    }

    private static int snapshotIndex(int x, int y, int z) {
        return (y * SectionInfo.SNAPSHOT_WIDTH + z) * SectionInfo.SNAPSHOT_WIDTH + x;
    }

    private final class AsyncScanJob {
        private final BlockPos center;
        private final int blockRadius;
        private final ProspectorMatcher matcher;
        private final int generation;
        private final AtomicInteger pendingTasks = new AtomicInteger();
        private final List<SectionInfo> sections = new ArrayList<>();
        private int sectionIndex;

        private AsyncScanJob(World world, BlockPos center, int range, ProspectorMatcher matcher, int generation) {
            this.center = center;
            this.blockRadius = rangeBlocks(range);
            this.matcher = matcher;
            this.generation = generation;
            int centerChunkX = center.getX() >> 4;
            int centerChunkZ = center.getZ() >> 4;
            int minChunkX = centerChunkX - range;
            int minChunkZ = centerChunkZ - range;
            int maxChunkX = centerChunkX + range;
            int maxChunkZ = centerChunkZ + range;

            for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
                for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                    Chunk chunk = world.getChunkProvider().getLoadedChunk(chunkX, chunkZ);
                    if (chunk == null) {
                        continue;
                    }

                    ExtendedBlockStorage[] storages = chunk.getBlockStorageArray();
                    int sectionMax = Math.min((world.getHeight() - 1) >> 4, storages.length - 1);
                    for (int sectionY = 0; sectionY <= sectionMax; sectionY++) {
                        ExtendedBlockStorage storage = storages[sectionY];
                        if (storage != null && !storage.isEmpty()) {
                            addSection(chunkX, chunkZ, sectionY);
                        }
                    }
                }
            }
            sections.sort(Comparator.comparingLong(section -> section.distanceSq));
        }

        private void addSection(int chunkX, int chunkZ, int sectionY) {
            int baseX = chunkX << 4;
            int baseY = sectionY << 4;
            int baseZ = chunkZ << 4;
            sections.add(new SectionInfo(baseX, baseY, baseZ, sectionDistanceSq(baseX, baseY, baseZ)));
        }

        private boolean pump(World world) {
            if (cancelled()) {
                return true;
            }

            int submitted = 0;
            long deadline = System.nanoTime() + SNAPSHOT_TIME_BUDGET_NANOS;
            while (sectionIndex < sections.size()
                    && submitted < SNAPSHOT_SECTIONS_PER_FRAME
                    && pendingTasks.get() < MAX_PENDING_SECTION_TASKS) {
                SectionSnapshot snapshot = sections.get(sectionIndex++).snapshot(world, center, blockRadius, generation, matcher);
                pendingTasks.incrementAndGet();
                scanExecutor.execute(() -> {
                    try {
                        ScanBatch batch = snapshot.scan(matcher);
                        if (batch.generation == scanGeneration && !batch.isDone()) {
                            pendingScanBatches.add(batch);
                        }
                    } finally {
                        pendingTasks.decrementAndGet();
                    }
                });
                submitted++;
                if (System.nanoTime() >= deadline) {
                    break;
                }
            }
            return sectionIndex >= sections.size() && pendingTasks.get() == 0;
        }

        private boolean cancelled() {
            return generation != scanGeneration;
        }

        private long sectionDistanceSq(int baseX, int baseY, int baseZ) {
            return axisDistanceSq(center.getX(), baseX, baseX + 15)
                    + axisDistanceSq(center.getY(), baseY, baseY + 15)
                    + axisDistanceSq(center.getZ(), baseZ, baseZ + 15);
        }

        private long axisDistanceSq(int value, int min, int max) {
            if (value < min) {
                long distance = min - value;
                return distance * distance;
            }
            if (value > max) {
                long distance = value - max;
                return distance * distance;
            }
            return 0L;
        }
    }

    private final class SectionInfo {
        private static final int SNAPSHOT_WIDTH = 18;

        private final int baseX;
        private final int baseY;
        private final int baseZ;
        private final long distanceSq;

        private SectionInfo(int baseX, int baseY, int baseZ, long distanceSq) {
            this.baseX = baseX;
            this.baseY = baseY;
            this.baseZ = baseZ;
            this.distanceSq = distanceSq;
        }

        private SectionSnapshot snapshot(World world, BlockPos center, int blockRadius, int generation, ProspectorMatcher matcher) {
            IBlockState[] states = new IBlockState[SNAPSHOT_WIDTH * SNAPSHOT_WIDTH * SNAPSHOT_WIDTH];
            int[] metas = new int[states.length];
            IBlockState air = Blocks.AIR.getDefaultState();
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            int height = world.getHeight();
            for (int y = 0; y < SNAPSHOT_WIDTH; y++) {
                int worldY = baseY + y - 1;
                for (int z = 0; z < SNAPSHOT_WIDTH; z++) {
                    int worldZ = baseZ + z - 1;
                    for (int x = 0; x < SNAPSHOT_WIDTH; x++) {
                        int worldX = baseX + x - 1;
                        IBlockState state = air;
                        if (worldY >= 0 && worldY < height) {
                            pos.setPos(worldX, worldY, worldZ);
                            if (world.isBlockLoaded(pos, false)) {
                                state = world.getBlockState(pos);
                            }
                        }
                        int index = snapshotIndex(x, y, z);
                        states[index] = state;
                        metas[index] = matcher.requiresWorldMeta(state) ? BlockTargets.scanMeta(world, pos, state) : ProspectorMatcher.UNKNOWN_META;
                    }
                }
            }
            return new SectionSnapshot(baseX, baseY, baseZ, center, blockRadius, generation, states, metas);
        }
    }

    private final class SectionSnapshot {
        private final int baseX;
        private final int baseY;
        private final int baseZ;
        private final BlockPos center;
        private final int blockRadius;
        private final int generation;
        private final IBlockState[] states;
        private final int[] metas;

        private SectionSnapshot(int baseX, int baseY, int baseZ, BlockPos center, int blockRadius, int generation, IBlockState[] states, int[] metas) {
            this.baseX = baseX;
            this.baseY = baseY;
            this.baseZ = baseZ;
            this.center = center;
            this.blockRadius = blockRadius;
            this.generation = generation;
            this.states = states;
            this.metas = metas;
        }

        private ScanBatch scan(ProspectorMatcher matcher) {
            List<ScanResult> results = new ArrayList<>();
            for (int y = 1; y <= 16; y++) {
                int worldY = baseY + y - 1;
                for (int z = 1; z <= 16; z++) {
                    int worldZ = baseZ + z - 1;
                    for (int x = 1; x <= 16; x++) {
                        int worldX = baseX + x - 1;
                        if (Math.abs(worldX - center.getX()) > blockRadius || Math.abs(worldZ - center.getZ()) > blockRadius) {
                            continue;
                        }

                        IBlockState state = state(x, y, z);
                        int meta = meta(x, y, z);
                        if (matcher.matches(state, meta) && hasVisibleFace(matcher, x, y, z)) {
                            Set<String> names = matcher.matchingNames(state, meta);
                            if (!names.isEmpty()) {
                                results.add(new ScanResult(worldX, worldY, worldZ));
                            }
                        }
                    }
                }
            }
            return new ScanBatch(generation, results);
        }

        private boolean hasVisibleFace(ProspectorMatcher matcher, int x, int y, int z) {
            if (!canEnclose(state(x, y, z))) {
                return true;
            }
            return !enclosedBy(matcher, x - 1, y, z) || !enclosedBy(matcher, x + 1, y, z)
                    || !enclosedBy(matcher, x, y - 1, z) || !enclosedBy(matcher, x, y + 1, z)
                    || !enclosedBy(matcher, x, y, z - 1) || !enclosedBy(matcher, x, y, z + 1);
        }

        private boolean enclosedBy(ProspectorMatcher matcher, int x, int y, int z) {
            IBlockState neighbor = state(x, y, z);
            return canEnclose(neighbor) && matcher.matches(neighbor, meta(x, y, z));
        }

        private IBlockState state(int x, int y, int z) {
            return states[snapshotIndex(x, y, z)];
        }

        private int meta(int x, int y, int z) {
            return metas[snapshotIndex(x, y, z)];
        }
    }

    private final class ScanBatch {
        private final int generation;
        private final List<ScanResult> results;
        private int index;

        private ScanBatch(int generation, List<ScanResult> results) {
            this.generation = generation;
            this.results = results;
        }

        private boolean isDone() {
            return index >= results.size();
        }

        private int apply(World world, int budget) {
            int applied = 0;
            while (applied < budget && index < results.size()) {
                ScanResult result = results.get(index++);
                addOrUpdateVisibleOre(world, result.x, result.y, result.z);
                applied++;
            }
            return applied;
        }
    }

    private static final class ScanResult {
        private final int x;
        private final int y;
        private final int z;

        private ScanResult(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private final class OverlayBlockAccess implements IBlockAccess {
        private World world;

        private void setWorld(World world) {
            this.world = world;
        }

        @Override
        public TileEntity getTileEntity(BlockPos pos) {
            return world == null ? null : world.getTileEntity(pos);
        }

        @Override
        public int getCombinedLight(BlockPos pos, int lightValue) {
            return FULL_BRIGHT;
        }

        @Override
        public IBlockState getBlockState(BlockPos pos) {
            TrackedOre ore = oreBlocks.get(pos.getX(), pos.getY(), pos.getZ());
            if (ore != null) {
                return ore.state;
            }
            // Interior targets are omitted from the mesh list but still occlude adjacent faces.
            if (world != null && !isOutsideLastRange(pos.getX(), pos.getY(), pos.getZ()) && world.isBlockLoaded(pos, false)) {
                IBlockState state = world.getBlockState(pos);
                if (matches(world, pos, state)) {
                    return state;
                }
            }
            return Blocks.AIR.getDefaultState();
        }

        @Override
        public boolean isAirBlock(BlockPos pos) {
            IBlockState state = getBlockState(pos);
            return state.getMaterial() == Material.AIR || state.getBlock() == Blocks.AIR;
        }

        @Override
        public Biome getBiome(BlockPos pos) {
            return world == null ? Biomes.PLAINS : world.getBiome(pos);
        }

        @Override
        public int getStrongPower(BlockPos pos, EnumFacing direction) {
            return 0;
        }

        @Override
        public WorldType getWorldType() {
            return world == null ? WorldType.DEFAULT : world.getWorldType();
        }

        @Override
        public boolean isSideSolid(BlockPos pos, EnumFacing side, boolean defaultValue) {
            return getBlockState(pos).isSideSolid(this, pos, side);
        }
    }

    private final class RenderGroup {
        private final long key;
        private final List<TrackedOre> ores = new ArrayList<>();
        private final EnumMap<BlockRenderLayer, VertexBuffer> buffers = new EnumMap<>(BlockRenderLayer.class);
        private final List<BlockPos> tiles = new ArrayList<>();
        private AxisAlignedBB bounds;
        private byte[] translucent;
        private double distanceSq;
        private long activeGeneration;
        private boolean active;
        private boolean urgentDirty;
        private boolean dirty = true;

        private RenderGroup(long key) {
            this.key = key;
        }

        private void add(TrackedOre ore) {
            ores.add(ore);
            bounds = bounds == null ? ore.bounds : bounds.union(ore.bounds);
            dirty = true;
        }

        private void remove(TrackedOre ore) {
            ores.remove(ore);
            // In particular, a removed selection must disappear before the next budgeted rebuild.
            delete();
            dirty = true;
        }

        private boolean isEmpty() {
            return ores.isEmpty();
        }

        private void rebuild(Minecraft minecraft, World world) {
            delete();
            dirty = false;
            urgentDirty = false;
            bounds = null;
            Iterator<TrackedOre> entries = ores.iterator();
            while (entries.hasNext()) {
                TrackedOre ore = entries.next();
                IBlockState state = world.isBlockLoaded(ore.pos, false) ? world.getBlockState(ore.pos) : Blocks.AIR.getDefaultState();
                Set<String> names = matchingNames(world, ore.pos, state);
                if (names.isEmpty() || !hasVisibleMatchedFace(world, ore.pos, state)) {
                    entries.remove();
                    oreBlocks.remove(ore.x, ore.y, ore.z);
                    markNeighborGroupsDirty(ore.x, ore.y, ore.z);
                    continue;
                }
                if (!state.equals(ore.state) || !names.equals(ore.oreNames)) {
                    ore.update(state, names);
                    markNeighborGroupsDirty(ore.x, ore.y, ore.z);
                }
                bounds = bounds == null ? ore.bounds : bounds.union(ore.bounds);
                ore.bakedTile = null;
                if (!ore.state.getBlock().hasTileEntity(ore.state)) {
                    continue;
                }
                TileEntity tile = world.getTileEntity(ore.pos);
                ore.bakedTile = tile;
                if (tile != null && TileEntityRendererDispatcher.instance.getRenderer(tile) != null) {
                    tiles.add(ore.pos);
                    bounds = bounds.union(tile.getRenderBoundingBox());
                }
            }

            if (ores.isEmpty()) {
                renderGroups.remove(key);
                if (active) {
                    activeRenderGroupCount--;
                }
                return;
            }

            BlockRendererDispatcher dispatcher = minecraft.getBlockRendererDispatcher();
            BlockRenderLayer previous = MinecraftForgeClient.getRenderLayer();
            try {
                for (BlockRenderLayer layer : BlockRenderLayer.values()) {
                    ForgeHooksClient.setRenderLayer(layer);
                    layerScratch.clear();
                    for (TrackedOre ore : ores) {
                        EnumBlockRenderType type = ore.state.getRenderType();
                        if (type != EnumBlockRenderType.INVISIBLE && type != EnumBlockRenderType.ENTITYBLOCK_ANIMATED
                                && ore.state.getBlock().canRenderInLayer(ore.state, layer)) {
                            appendBlock(dispatcher, world, ore);
                        }
                    }
                    layerScratch.flip();
                    if (!layerScratch.hasRemaining()) {
                        continue;
                    }
                    if (layer == BlockRenderLayer.TRANSLUCENT) {
                        translucent = new byte[layerScratch.remaining()];
                        layerScratch.get(translucent);
                    } else {
                        VertexBuffer vbo = new VertexBuffer(DefaultVertexFormats.BLOCK);
                        vbo.bufferData(layerScratch);
                        buffers.put(layer, vbo);
                    }
                }
            } finally {
                ForgeHooksClient.setRenderLayer(previous);
            }
        }

        private boolean hasGeometry() {
            return !buffers.isEmpty() || translucent != null || !tiles.isEmpty();
        }

        private void delete() {
            for (VertexBuffer buffer : buffers.values()) {
                buffer.deleteGlBuffers();
            }
            buffers.clear();
            tiles.clear();
            translucent = null;
        }

        private boolean setActive(boolean next) {
            if (active != next) {
                active = next;
                dirty = true;
                if (!next) {
                    delete();
                }
            }
            return active;
        }
    }

    private static final class TrackedOre implements ProspectorOverlaySet.Entry {
        private final int x;
        private final int y;
        private final int z;
        private final BlockPos pos;
        private final AxisAlignedBB bounds;
        private IBlockState state;
        private Set<String> oreNames;
        private TileEntity bakedTile;

        private TrackedOre(int x, int y, int z, IBlockState state, Set<String> oreNames) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.pos = new BlockPos(x, y, z);
            this.bounds = new AxisAlignedBB(x, y, z, x + 1.0D, y + 1.0D, z + 1.0D);
            this.state = state;
            this.oreNames = new LinkedHashSet<>(oreNames);
        }

        private void update(IBlockState state, Set<String> oreNames) {
            this.state = state;
            this.oreNames = new LinkedHashSet<>(oreNames);
        }

        @Override
        public int x() {
            return x;
        }

        @Override
        public int y() {
            return y;
        }

        @Override
        public int z() {
            return z;
        }

        @Override
        public Set<String> oreNames() {
            return Collections.unmodifiableSet(oreNames);
        }
    }

    private final class ClientWorldListener implements IWorldEventListener {
        @Override
        public void notifyBlockUpdate(World world, BlockPos pos, IBlockState oldState, IBlockState newState, int flags) {
            handleBlockUpdate(world, pos, oldState, newState);
        }

        @Override
        public void notifyLightSet(BlockPos pos) {
        }

        @Override
        public void markBlockRangeForRenderUpdate(int x1, int y1, int z1, int x2, int y2, int z2) {
            handleRenderRangeUpdate(x1, y1, z1, x2, y2, z2);
        }

        @Override
        public void playSoundToAllNearExcept(EntityPlayer player, SoundEvent soundIn, SoundCategory category, double x, double y, double z, float volume, float pitch) {
        }

        @Override
        public void playRecord(SoundEvent soundIn, BlockPos pos) {
        }

        @Override
        public void spawnParticle(int particleID, boolean ignoreRange, double xCoord, double yCoord, double zCoord, double xSpeed, double ySpeed, double zSpeed, int... parameters) {
        }

        @Override
        public void spawnParticle(int id, boolean ignoreRange, boolean minimiseParticleLevel, double x, double y, double z, double xSpeed, double ySpeed, double zSpeed, int... parameters) {
        }

        @Override
        public void onEntityAdded(Entity entityIn) {
        }

        @Override
        public void onEntityRemoved(Entity entityIn) {
        }

        @Override
        public void broadcastSound(int soundID, BlockPos pos, int data) {
        }

        @Override
        public void playEvent(EntityPlayer player, int type, BlockPos blockPosIn, int data) {
        }

        @Override
        public void sendBlockBreakProgress(int breakerId, BlockPos pos, int progress) {
        }
    }

}
