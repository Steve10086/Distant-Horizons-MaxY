package com.seibel.distanthorizons.core.render;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.jetbrains.annotations.Nullable;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 3D world-space volumetric GapFog distance field for Distant Horizons exposed cross-sections,
 * ported directly from MaxY's {@code GapFog} / {@code GapField} architecture.
 *
 * <p>Stores per-16x16x16-section distances to visible exposed cross-section void cells in a two-channel
 * ({@code RG8}) 3D texture:
 * <ul>
 *   <li><b>R channel (body)</b>: distance to cut-adjacent void cells with rendered DH terrain behind them
 *       along the camera's line of sight — ray-marched volumetrically in {@code dh_fade.frag} so foreground
 *       fog naturally wraps caves and hides farther terrain while closer foreground terrain stays 100% crisp.</li>
 *   <li><b>G channel (around)</b>: distance to cut-adjacent void cells with only void behind them — smoothly
 *       fades the surrounding terrain surface into the live sky.</li>
 * </ul>
 */
public final class DhGapFogField
{
	public static final DhGapFogField INSTANCE = new DhGapFogField();
	
	/** Distances are stored up to this many blocks (0..255 in a byte); farther means "no gap near". */
	public static final float CAP = 96.0f;
	/** Sections of margin around the gaps' bounding box: past it every distance is at the cap. */
	public static final int MARGIN = 6;
	/** Centre-to-centre distance of a cell with no gap near (the field's fill). */
	private static final float NONE = CAP + 8.0f;
	private static final float FULL_FOG = 12.0f;
	private static final float NO_FOG = 32.0f;
	private static final float LEAD = 0.1f;
	private static final float RAMP = 0.8f;
	
	/** Max horizontal radius (in 16-block sections) around the camera covered by the 3D field (48 * 16 = 768 blocks). */
	private static final int MAX_HORIZ_SECTIONS = 48;
	/** Max vertical radius (in 16-block sections) around the camera covered by the 3D field (18 * 16 = 288 blocks). */
	private static final int MAX_VERT_SECTIONS = 18;
	/** Max raycast reach (in blocks) for checking whether rendered terrain lies behind a gap. */
	private static final double TERRAIN_BEHIND_REACH = 768.0;
	/** Step size (in blocks) for the terrain-behind line-of-sight check. */
	private static final double SIGHT_STEP = 8.0;
	/** Minimum interval between target refreshes (150 ms). */
	private static final long REFRESH_INTERVAL_NANOS = 150_000_000L;
	/** Transition duration when gap targets change (500 ms, cosine-eased in perceptual opacity space). */
	private static final long FADE_NANOS = 500_000_000L;
	private static final long START_NANOS = System.nanoTime();
	
	private static final int TABLE = 1024;
	private static final float[][] SEEDS = new float[2][TABLE + 1];
	private static final byte[][] BYTES = new byte[2][TABLE + 1];
	private static final int[][] BEFORE = buildBeforeOffsets();
	private static final float[] BEFORE_WEIGHT = buildBeforeWeights(BEFORE);
	
	static
	{
		for (int kind = 0; kind < 2; kind++)
		{
			for (int index = 0; index <= TABLE; index++)
			{
				float low = 0.0f;
				float high = NONE;
				for (int step = 0; step < 30; step++)
				{
					float middle = (low + high) * 0.5f;
					if (virtualOf(middle, kind == 1) > index / (float) TABLE)
					{
						low = middle;
					}
					else
					{
						high = middle;
					}
				}
				SEEDS[kind][index] = (low + high) * 0.5f;
				BYTES[kind][index] = encode(SEEDS[kind][index]);
			}
		}
	}
	
	/** Per-LodRenderSection extracted cut-edge void sections and occupied 16x16 chunk Y-bounds. */
	public static final class SectionGapData
	{
		public static final SectionGapData EMPTY = new SectionGapData(new long[0], new long[0], new long[0]);
		
		public final long[] gapSections;
		public final long[] chunkKeys;
		public final long[] chunkMinMaxY;
		
		public SectionGapData(long[] gapSections, long[] chunkKeys, long[] chunkMinMaxY)
		{
			this.gapSections = gapSections;
			this.chunkKeys = chunkKeys;
			this.chunkMinMaxY = chunkMinMaxY;
		}
	}
	
	/** Built 3D RG8 field frame handed from background builder thread to render thread for glTexImage3D upload. */
	public static final class BuiltFrame
	{
		public final int generation;
		public final int lowX;
		public final int lowY;
		public final int lowZ;
		public final int nx;
		public final int ny;
		public final int nz;
		@Nullable
		public final ByteBuffer data;
		public final boolean animating;
		
		BuiltFrame(int generation, int lowX, int lowY, int lowZ, int nx, int ny, int nz, @Nullable ByteBuffer data, boolean animating)
		{
			this.generation = generation;
			this.lowX = lowX;
			this.lowY = lowY;
			this.lowZ = lowZ;
			this.nx = nx;
			this.ny = ny;
			this.nz = nz;
			this.data = data;
			this.animating = animating;
		}
	}
	
	private static final class SectionEntry
	{
		volatile SectionGapData data = SectionGapData.EMPTY;
		volatile boolean enabled = false;
	}
	
	private static final class Target
	{
		final long[] positions;
		final boolean[] behind;
		
		Target(long[] positions, boolean[] behind)
		{
			this.positions = positions;
			this.behind = behind;
		}
	}
	
	private final ConcurrentHashMap<Long, SectionEntry> sections = new ConcurrentHashMap<>();
	private final AtomicLong structureVersion = new AtomicLong(0);
	private final ExecutorService builder = Executors.newSingleThreadExecutor(task ->
	{
		Thread t = new Thread(task, "MaxY DH gap field");
		t.setDaemon(true);
		return t;
	});
	private final AtomicBoolean building = new AtomicBoolean(false);
	private final AtomicReference<BuiltFrame> ready = new AtomicReference<>(null);
	private final Animator animator = new Animator();
	
	private volatile String currentLevelId = null;
	private volatile int generation = 0;
	
	// Render-thread state
	private long lastStructureVersion = -1L;
	private long lastCameraSection = Long.MIN_VALUE;
	private long lastRefreshNanos = Long.MIN_VALUE / 2;
	private boolean animating = false;
	private boolean hasField = false;
	private int minBlockX = 0;
	private int minBlockY = 0;
	private int minBlockZ = 0;
	private int sizeX = 0;
	private int sizeY = 0;
	private int sizeZ = 0;
	
	// Builder-thread state
	private Target lastTarget = new Target(new long[0], new boolean[0]);
	
	private DhGapFogField() { }
	
	
	//=====================//
	// coordinate packing  //
	//=====================//
	
	public static long packSection(int sx, int sy, int sz)
	{
		return (((long) sx & 0x3FFFFFL) << 42) | (((long) sz & 0x3FFFFFL) << 20) | ((long) sy & 0xFFFFFL);
	}
	
	public static int unpackSectionX(long packed) { return (int) (packed >> 42); }
	public static int unpackSectionZ(long packed) { return (int) ((packed << 22) >> 42); }
	public static int unpackSectionY(long packed) { return (int) ((packed << 44) >> 44); }
	
	public static long packChunk(int cx, int cz)
	{
		return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
	}
	
	public static long packMinMaxY(int minY, int maxY)
	{
		return ((long) minY << 32) | (maxY & 0xFFFFFFFFL);
	}
	
	public static int unpackMinY(long packed) { return (int) (packed >> 32); }
	public static int unpackMaxY(long packed) { return (int) packed; }
	
	
	//=====================//
	// section lifecycle   //
	//=====================//
	
	private void ensureLevel(String levelId)
	{
		if (levelId == null)
		{
			return;
		}
		if (!levelId.equals(this.currentLevelId))
		{
			synchronized (this)
			{
				if (!levelId.equals(this.currentLevelId))
				{
					this.currentLevelId = levelId;
					this.sections.clear();
					this.generation++;
					this.ready.set(null);
					this.structureVersion.incrementAndGet();
				}
			}
		}
	}
	
	public void updateSection(String levelId, long sectionPos, SectionGapData data)
	{
		this.ensureLevel(levelId);
		SectionEntry entry = this.sections.computeIfAbsent(sectionPos, k -> new SectionEntry());
		entry.data = (data != null) ? data : SectionGapData.EMPTY;
		this.structureVersion.incrementAndGet();
	}
	
	public void setSectionEnabled(String levelId, long sectionPos, boolean enabled)
	{
		this.ensureLevel(levelId);
		if (enabled)
		{
			SectionEntry entry = this.sections.computeIfAbsent(sectionPos, k -> new SectionEntry());
			if (!entry.enabled)
			{
				entry.enabled = true;
				this.structureVersion.incrementAndGet();
			}
		}
		else
		{
			SectionEntry entry = this.sections.get(sectionPos);
			if (entry != null && entry.enabled)
			{
				entry.enabled = false;
				this.structureVersion.incrementAndGet();
			}
		}
	}
	
	public void removeSection(long sectionPos)
	{
		SectionEntry removed = this.sections.remove(sectionPos);
		if (removed != null)
		{
			this.structureVersion.incrementAndGet();
		}
	}
	
	
	//=====================//
	// per-frame driver    //
	//=====================//
	
	/**
	 * Called once per frame on the render thread before binding {@code dh_fade.frag}.
	 * Returns a newly built 3D RG8 field frame whenever an upload to OpenGL is needed, or {@code null}
	 * if the existing uploaded 3D texture is still current.
	 */
	@Nullable
	public BuiltFrame pollFrame(String levelId, double camX, double camY, double camZ)
	{
		if (levelId == null || !levelId.equals(this.currentLevelId))
		{
			this.hasField = false;
			this.animating = false;
			this.lastStructureVersion = -1L;
			this.lastCameraSection = Long.MIN_VALUE;
			return null;
		}
		
		BuiltFrame uploadFrame = null;
		BuiltFrame built = this.ready.getAndSet(null);
		if (built != null && built.generation == this.generation)
		{
			if (built.data == null)
			{
				this.hasField = false;
				this.animating = false;
			}
			else
			{
				this.minBlockX = built.lowX * 16;
				this.minBlockY = built.lowY * 16;
				this.minBlockZ = built.lowZ * 16;
				this.sizeX = built.nx;
				this.sizeY = built.ny;
				this.sizeZ = built.nz;
				this.hasField = true;
				this.animating = built.animating;
				uploadFrame = built;
			}
		}
		
		long now = System.nanoTime();
		long ver = this.structureVersion.get();
		long camSec = packSection(
			Math.floorDiv((int) Math.floor(camX), 16),
			Math.floorDiv((int) Math.floor(camY), 16),
			Math.floorDiv((int) Math.floor(camZ), 16));
		
		boolean needRefresh = (ver != this.lastStructureVersion)
			|| (camSec != this.lastCameraSection && (now - this.lastRefreshNanos) >= REFRESH_INTERVAL_NANOS);
		
		if ((needRefresh || this.animating) && this.building.compareAndSet(false, true))
		{
			final boolean doRefresh = needRefresh;
			if (doRefresh)
			{
				this.lastStructureVersion = ver;
				this.lastCameraSection = camSec;
				this.lastRefreshNanos = now;
			}
			final int forGen = this.generation;
			this.builder.execute(() ->
			{
				try
				{
					Target next = doRefresh ? this.collectTarget(camX, camY, camZ) : null;
					BuiltFrame frame = this.animator.step(forGen, next, System.nanoTime());
					this.ready.set(frame);
				}
				finally
				{
					this.building.set(false);
				}
			});
		}
		
		return uploadFrame;
	}
	
	public boolean hasField() { return this.hasField; }
	public int getMinBlockX() { return this.minBlockX; }
	public int getMinBlockY() { return this.minBlockY; }
	public int getMinBlockZ() { return this.minBlockZ; }
	public float getSizeBlockX() { return this.sizeX * 16.0f; }
	public float getSizeBlockY() { return this.sizeY * 16.0f; }
	public float getSizeBlockZ() { return this.sizeZ * 16.0f; }
	public float getFlowTimeSeconds() { return (float) ((System.nanoTime() - START_NANOS) / 1.0e9 % 3600.0); }
	
	
	//=====================//
	// target collection   //
	//=====================//
	
	@Nullable
	private Target collectTarget(double camX, double camY, double camZ)
	{
		int camSx = Math.floorDiv((int) Math.floor(camX), 16);
		int camSy = Math.floorDiv((int) Math.floor(camY), 16);
		int camSz = Math.floorDiv((int) Math.floor(camZ), 16);
		
		LongOpenHashSet gapSet = new LongOpenHashSet();
		Long2LongOpenHashMap occupiedChunks = new Long2LongOpenHashMap();
		occupiedChunks.defaultReturnValue(Long.MIN_VALUE);
		
		int chunkReach = MAX_HORIZ_SECTIONS + 32;
		
		for (Map.Entry<Long, SectionEntry> mapEntry : this.sections.entrySet())
		{
			SectionEntry entry = mapEntry.getValue();
			if (!entry.enabled)
			{
				continue;
			}
			SectionGapData data = entry.data;
			if (data == null)
			{
				continue;
			}
			
			// Accumulate occupied 16x16 chunk height bounds for terrain-behind raycasting
			long[] cKeys = data.chunkKeys;
			long[] cY = data.chunkMinMaxY;
			for (int i = 0; i < cKeys.length; i++)
			{
				long ck = cKeys[i];
				int cx = (int) (ck >> 32);
				int cz = (int) ck;
				if (Math.abs(cx - camSx) > chunkReach || Math.abs(cz - camSz) > chunkReach)
				{
					continue;
				}
				long mm = cY[i];
				long prev = occupiedChunks.get(ck);
				if (prev == Long.MIN_VALUE)
				{
					occupiedChunks.put(ck, mm);
				}
				else
				{
					int minY = Math.min(unpackMinY(prev), unpackMinY(mm));
					int maxY = Math.max(unpackMaxY(prev), unpackMaxY(mm));
					occupiedChunks.put(ck, packMinMaxY(minY, maxY));
				}
			}
			
			// Collect cut-adjacent void sections within the 3D field window around the camera
			long[] gaps = data.gapSections;
			for (int i = 0; i < gaps.length; i++)
			{
				long g = gaps[i];
				int gx = unpackSectionX(g);
				int gy = unpackSectionY(g);
				int gz = unpackSectionZ(g);
				if (Math.abs(gx - camSx) <= MAX_HORIZ_SECTIONS
					&& Math.abs(gz - camSz) <= MAX_HORIZ_SECTIONS
					&& Math.abs(gy - camSy) <= MAX_VERT_SECTIONS)
				{
					gapSet.add(g);
				}
			}
		}
		
		int count = gapSet.size();
		long[] positions = new long[count];
		boolean[] behind = new boolean[count];
		int idx = 0;
		it.unimi.dsi.fastutil.longs.LongIterator it = gapSet.iterator();
		while (it.hasNext())
		{
			positions[idx++] = it.nextLong();
		}
		Arrays.sort(positions);
		for (int i = 0; i < count; i++)
		{
			long g = positions[i];
			behind[i] = hasTerrainBehind(
				occupiedChunks, camX, camY, camZ,
				unpackSectionX(g), unpackSectionY(g), unpackSectionZ(g));
		}
		
		if (Arrays.equals(positions, this.lastTarget.positions) && Arrays.equals(behind, this.lastTarget.behind))
		{
			return null;
		}
		this.lastTarget = new Target(positions, behind);
		return this.lastTarget;
	}
	
	private static boolean hasTerrainBehind(
		Long2LongOpenHashMap occupiedChunks,
		double camX, double camY, double camZ,
		int gx, int gy, int gz)
	{
		double toX = gx * 16.0 + 8.0 - camX;
		double toY = gy * 16.0 + 8.0 - camY;
		double toZ = gz * 16.0 + 8.0 - camZ;
		double len = Math.sqrt(toX * toX + toY * toY + toZ * toZ);
		if (len < 1.0e-6)
		{
			return false;
		}
		double dirX = toX / len;
		double dirY = toY / len;
		double dirZ = toZ / len;
		
		for (double t = len + SIGHT_STEP; t <= len + TERRAIN_BEHIND_REACH; t += SIGHT_STEP)
		{
			int bx = (int) Math.floor(camX + dirX * t);
			int by = (int) Math.floor(camY + dirY * t);
			int bz = (int) Math.floor(camZ + dirZ * t);
			int sx = bx >> 4;
			int sy = by >> 4;
			int sz = bz >> 4;
			if (sx == gx && sy == gy && sz == gz)
			{
				continue;
			}
			long mm = occupiedChunks.get(packChunk(sx, sz));
			if (mm != Long.MIN_VALUE)
			{
				int minY = unpackMinY(mm);
				int maxY = unpackMaxY(mm);
				if (by >= minY && by <= maxY)
				{
					return true;
				}
			}
		}
		return false;
	}
	
	
	//=====================//
	// 3D chamfer + ease   //
	//=====================//
	
	private static int[][] buildBeforeOffsets()
	{
		int[][] offsets = new int[13][];
		int count = 0;
		for (int oz = -1; oz <= 1; oz++)
		{
			for (int oy = -1; oy <= 1; oy++)
			{
				for (int ox = -1; ox <= 1; ox++)
				{
					if (oz < 0 || (oz == 0 && oy < 0) || (oz == 0 && oy == 0 && ox < 0))
					{
						offsets[count++] = new int[] { ox, oy, oz };
					}
				}
			}
		}
		return offsets;
	}
	
	private static float[] buildBeforeWeights(int[][] offsets)
	{
		float[] weights = new float[offsets.length];
		for (int i = 0; i < offsets.length; i++)
		{
			int[] o = offsets[i];
			weights[i] = (float) (16.0 * Math.sqrt(o[0] * o[0] + o[1] * o[1] + o[2] * o[2]));
		}
		return weights;
	}
	
	private static void chamfer3D(float[] distance, int nx, int ny, int nz)
	{
		for (int z = 0; z < nz; z++)
		{
			for (int y = 0; y < ny; y++)
			{
				for (int x = 0; x < nx; x++)
				{
					relax3D(distance, nx, ny, nz, x, y, z, 1);
				}
			}
		}
		for (int z = nz - 1; z >= 0; z--)
		{
			for (int y = ny - 1; y >= 0; y--)
			{
				for (int x = nx - 1; x >= 0; x--)
				{
					relax3D(distance, nx, ny, nz, x, y, z, -1);
				}
			}
		}
	}
	
	private static void relax3D(float[] distance, int nx, int ny, int nz, int x, int y, int z, int sign)
	{
		int index = x + nx * (y + ny * z);
		float best = distance[index];
		for (int n = 0; n < BEFORE.length; n++)
		{
			int ox = x + sign * BEFORE[n][0];
			int oy = y + sign * BEFORE[n][1];
			int oz = z + sign * BEFORE[n][2];
			if (ox < 0 || oy < 0 || oz < 0 || ox >= nx || oy >= ny || oz >= nz)
			{
				continue;
			}
			float cand = distance[ox + nx * (oy + ny * oz)] + BEFORE_WEIGHT[n];
			if (cand < best)
			{
				best = cand;
			}
		}
		distance[index] = best;
	}
	
	private static float virtualOf(float seed, boolean body)
	{
		if (seed >= NO_FOG)
		{
			return LEAD * Math.max(0.0f, 1.0f - (seed - NO_FOG) / (NONE - NO_FOG));
		}
		if (seed > FULL_FOG)
		{
			return LEAD + (RAMP - LEAD) * opacity(seed, body);
		}
		return RAMP + (1.0f - RAMP) * (1.0f - seed / FULL_FOG);
	}
	
	private static float opacity(float seed, boolean body)
	{
		float raw = Math.max(0.0f, seed - 8.0f);
		float dist = raw < 8.0f ? Math.max(2.0f * (raw - 4.0f), 0.0f) : raw;
		float x = Math.min(1.0f, dist / 24.0f);
		float fade = 1.0f - x * x * (3.0f - 2.0f * x);
		return body ? 1.0f - (float) Math.exp(-8.0f * fade * fade * fade) : fade;
	}
	
	private static byte encode(float centreDistance)
	{
		float toBox = Math.max(0.0f, Math.min(CAP, centreDistance - 8.0f));
		return (byte) Math.round(toBox / CAP * 255.0f);
	}
	
	private static byte byteOf(float value, boolean body)
	{
		return BYTES[body ? 1 : 0][Math.round(Math.max(0.0f, Math.min(1.0f, value)) * TABLE)];
	}
	
	private static float ease(float progress)
	{
		return (1.0f - (float) Math.cos(Math.PI * progress)) * 0.5f;
	}
	
	private static final class Animator
	{
		private static final float[] NO_CELLS = new float[0];
		private static final float SHOWN = 0.003f;
		
		private int generation = -1;
		private int lowX;
		private int lowY;
		private int lowZ;
		private int nx;
		private int ny;
		private int nz;
		private float[] bodyFrom = NO_CELLS;
		private float[] bodyTo = NO_CELLS;
		private float[] aroundFrom = NO_CELLS;
		private float[] aroundTo = NO_CELLS;
		private long startNanos;
		private ByteBuffer buffer;
		
		BuiltFrame step(int forGeneration, @Nullable Target next, long now)
		{
			if (forGeneration != this.generation)
			{
				this.generation = forGeneration;
				this.nx = 0;
			}
			if (next != null)
			{
				this.retarget(next, now);
			}
			if (this.nx == 0)
			{
				return new BuiltFrame(forGeneration, 0, 0, 0, 0, 0, 0, null, false);
			}
			float progress = Math.max(0.0f, Math.min(1.0f, (float) (now - this.startNanos) / FADE_NANOS));
			boolean moving = progress < 1.0f;
			float eased = ease(progress);
			int cells = this.nx * this.ny * this.nz;
			if (this.buffer == null || this.buffer.capacity() < cells * 2)
			{
				this.buffer = ByteBuffer.allocateDirect(cells * 2);
			}
			this.buffer.clear().limit(cells * 2);
			boolean any = false;
			for (int i = 0; i < cells; i++)
			{
				float body = this.bodyFrom[i] + (this.bodyTo[i] - this.bodyFrom[i]) * eased;
				float around = this.aroundFrom[i] + (this.aroundTo[i] - this.aroundFrom[i]) * eased;
				this.buffer.put(i * 2, byteOf(body, true));
				this.buffer.put(i * 2 + 1, byteOf(around, false));
				any |= (body > SHOWN || around > SHOWN);
			}
			if (!moving && !any)
			{
				this.nx = 0;
				return new BuiltFrame(forGeneration, 0, 0, 0, 0, 0, 0, null, false);
			}
			return new BuiltFrame(forGeneration, this.lowX, this.lowY, this.lowZ, this.nx, this.ny, this.nz, this.buffer, moving);
		}
		
		private void retarget(Target next, long now)
		{
			boolean wasEmpty = (this.nx == 0);
			float eased = wasEmpty ? 1.0f : ease(Math.max(0.0f, Math.min(1.0f, (float) (now - this.startNanos) / FADE_NANOS)));
			int oldCells = this.nx * this.ny * this.nz;
			float[] shownBody = new float[oldCells];
			float[] shownAround = new float[oldCells];
			int fromX = Integer.MAX_VALUE;
			int fromY = Integer.MAX_VALUE;
			int fromZ = Integer.MAX_VALUE;
			int toX = Integer.MIN_VALUE;
			int toY = Integer.MIN_VALUE;
			int toZ = Integer.MIN_VALUE;
			for (int i = 0; i < oldCells; i++)
			{
				shownBody[i] = this.bodyFrom[i] + (this.bodyTo[i] - this.bodyFrom[i]) * eased;
				shownAround[i] = this.aroundFrom[i] + (this.aroundTo[i] - this.aroundFrom[i]) * eased;
				if (shownBody[i] > SHOWN || shownAround[i] > SHOWN)
				{
					int x = this.lowX + i % this.nx;
					int y = this.lowY + (i / this.nx) % this.ny;
					int z = this.lowZ + i / (this.nx * this.ny);
					if (x < fromX) fromX = x;
					if (y < fromY) fromY = y;
					if (z < fromZ) fromZ = z;
					if (x > toX) toX = x;
					if (y > toY) toY = y;
					if (z > toZ) toZ = z;
				}
			}
			for (long pos : next.positions)
			{
				int gx = unpackSectionX(pos);
				int gy = unpackSectionY(pos);
				int gz = unpackSectionZ(pos);
				if (gx - MARGIN < fromX) fromX = gx - MARGIN;
				if (gy - MARGIN < fromY) fromY = gy - MARGIN;
				if (gz - MARGIN < fromZ) fromZ = gz - MARGIN;
				if (gx + MARGIN > toX) toX = gx + MARGIN;
				if (gy + MARGIN > toY) toY = gy + MARGIN;
				if (gz + MARGIN > toZ) toZ = gz + MARGIN;
			}
			if (fromX > toX)
			{
				this.nx = 0;
				this.startNanos = now;
				return;
			}
			int newNx = toX - fromX + 1;
			int newNy = toY - fromY + 1;
			int newNz = toZ - fromZ + 1;
			int cells = newNx * newNy * newNz;
			float[] bodyPrev = new float[cells];
			float[] aroundPrev = new float[cells];
			float[] bodyDist = new float[cells];
			float[] aroundDist = new float[cells];
			Arrays.fill(bodyDist, NONE);
			Arrays.fill(aroundDist, NONE);
			for (int i = 0; i < oldCells; i++)
			{
				int x = this.lowX + i % this.nx - fromX;
				int y = this.lowY + (i / this.nx) % this.ny - fromY;
				int z = this.lowZ + i / (this.nx * this.ny) - fromZ;
				if (x >= 0 && y >= 0 && z >= 0 && x < newNx && y < newNy && z < newNz)
				{
					int cell = x + newNx * (y + newNy * z);
					bodyPrev[cell] = shownBody[i];
					aroundPrev[cell] = shownAround[i];
				}
			}
			for (int i = 0; i < next.positions.length; i++)
			{
				long pos = next.positions[i];
				int cell = (unpackSectionX(pos) - fromX)
					+ newNx * ((unpackSectionY(pos) - fromY) + newNy * (unpackSectionZ(pos) - fromZ));
				(next.behind[i] ? bodyDist : aroundDist)[cell] = 0.0f;
			}
			chamfer3D(bodyDist, newNx, newNy, newNz);
			chamfer3D(aroundDist, newNx, newNy, newNz);
			for (int i = 0; i < cells; i++)
			{
				bodyDist[i] = virtualOf(bodyDist[i], true);
				aroundDist[i] = virtualOf(aroundDist[i], false);
			}
			this.lowX = fromX;
			this.lowY = fromY;
			this.lowZ = fromZ;
			this.nx = newNx;
			this.ny = newNy;
			this.nz = newNz;
			if (wasEmpty)
			{
				// First build snaps immediately so initial frames already have volumetric fog in place
				this.bodyFrom = bodyDist;
				this.aroundFrom = aroundDist;
				this.bodyTo = bodyDist;
				this.aroundTo = aroundDist;
				this.startNanos = now - FADE_NANOS;
			}
			else
			{
				this.bodyFrom = bodyPrev;
				this.aroundFrom = aroundPrev;
				this.bodyTo = bodyDist;
				this.aroundTo = aroundDist;
				this.startNanos = now;
			}
		}
	}
}
