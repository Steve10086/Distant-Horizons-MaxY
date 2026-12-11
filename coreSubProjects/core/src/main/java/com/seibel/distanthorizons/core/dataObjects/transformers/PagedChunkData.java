package com.seibel.distanthorizons.core.dataObjects.transformers;

import com.seibel.distanthorizons.api.enums.config.EDhApiWorldCompressionMode;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.pos.VerticalPages;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.core.util.objects.DataCorruptedException;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.longs.LongArrayList;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.function.LongFunction;

/**
 * Live chunk data for paged levels and sparse chunks: one data source per page the chunk holds something on, and where
 * the chunk holds no section the data already stored is kept.
 */
public final class PagedChunkData
{
	private PagedChunkData() { }
	
	
	/**
	 * @param stored loads what is already saved for a position
	 * @return the sources to save, which the caller closes; null if the chunk can be converted the ordinary way
	 */
	public static List<FullDataSourceV2> create(ILevelWrapper level, IChunkWrapper chunk, LongFunction<FullDataSourceV2> stored)
	{
		boolean paged = VerticalPages.isPaged(level);
		int[] known = chunk.getKnownSectionYs();
		if (!paged && known == null)
		{
			return null;
		}
		
		IntSet pages = new IntLinkedOpenHashSet();
		if (!paged)
		{
			pages.add(0);
		}
		else if (known == null)
		{
			for (int page = VerticalPages.pageOf(level, chunk.getMinNonEmptyHeight()); 
				page <= VerticalPages.pageOf(level, chunk.getExclusiveMaxBuildHeight() - 1); page++)
			{
				pages.add(page);
			}
		}
		else
		{
			for (int sectionY : known)
			{
				pages.add(VerticalPages.pageOf(level, sectionY * 16));
			}
		}
		
		ArrayList<FullDataSourceV2> sources = new ArrayList<>(pages.size());
		for (int page : pages)
		{
			FullDataSourceV2 source = LodDataBuilder.createFromChunk(level, chunk, page);
			if (source == null)
			{
				continue;
			}
			if (known != null)
			{
				try (FullDataSourceV2 old = stored.apply(source.getPos()))
				{
					if (old == null)
					{
						// shutting down: saving without the stored blocks would overwrite them with air
						source.close();
						continue;
					}
					int pageMinY = paged ? VerticalPages.minY(level, source.getPos()) : chunk.getInclusiveMinBuildHeight();
					keepUnknown(source, old, chunk, known, pageMinY);
				}
			}
			sources.add(source);
		}
		return sources;
	}
	
	/**
	 * Lays a generated chunk over surface generated data: what the chunk holds replaces it, the rest stays,
	 * and the chunk's columns count as fully generated.
	 */
	public static void overlay(ILevelWrapper level, IChunkWrapper chunk, FullDataSourceV2 target)
	{
		int[] known = chunk.getKnownSectionYs();
		if (known == null)
		{
			return; // only sparse chunks reach paged levels; leave the surface data
		}
		
		IntSet pages = new IntLinkedOpenHashSet();
		for (int sectionY : known)
		{
			pages.add(VerticalPages.pageOf(level, sectionY * 16));
		}
		
		for (int page : pages)
		{
			try (FullDataSourceV2 source = LodDataBuilder.createFromChunk(level, chunk, page))
			{
				if (source == null)
				{
					continue;
				}
				
				FullDataSourceV2 under = (page == 0) ? target : target.getPage(page);
				if (under == null)
				{
					under = target.addPage(page);
				}
				keepUnknown(source, under, chunk, known, VerticalPages.minY(level, source.getPos()));
				under.updateFromDataSource(source);
			}
		}
		
		// page 0 is what marks the section generated, even where the chunk holds nothing on it
		int offsetX = (chunk.getChunkPos().getX() & (FullDataSourceV2.NUMB_OF_CHUNKS_WIDE - 1)) * 16;
		int offsetZ = (chunk.getChunkPos().getZ() & (FullDataSourceV2.NUMB_OF_CHUNKS_WIDE - 1)) * 16;
		EDhApiWorldCompressionMode compression = Config.Common.LodBuilding.worldCompression.get();
		for (int x = offsetX; x < offsetX + 16; x++)
		{
			for (int z = offsetZ; z < offsetZ + 16; z++)
			{
				LongArrayList column = target.getColumnAtRelPos(x, z);
				if (column != null)
				{
					target.setSingleColumn(column, x, z, EDhApiWorldGenerationStep.LIGHT, compression);
				}
			}
		}
	}
	
	/** Puts the stored blocks back wherever the chunk holds no section. */
	private static void keepUnknown(FullDataSourceV2 source, FullDataSourceV2 old, IChunkWrapper chunk, int[] known, int pageMinY)
	{
		BitSet held = new BitSet();
		for (int sectionY : known)
		{
			int bottom = sectionY * 16 - pageMinY;
			if (bottom + 16 > 0 && bottom < FullDataPointUtil.HEIGHT_MASK)
			{
				held.set(Math.max(0, bottom), bottom + 16);
			}
		}
		
		int offsetX = (chunk.getChunkPos().getX() & (FullDataSourceV2.NUMB_OF_CHUNKS_WIDE - 1)) * 16;
		int offsetZ = (chunk.getChunkPos().getZ() & (FullDataSourceV2.NUMB_OF_CHUNKS_WIDE - 1)) * 16;
		EDhApiWorldCompressionMode compression = Config.Common.LodBuilding.worldCompression.get();
		long[] blocks = new long[FullDataPointUtil.HEIGHT_MASK + 1];
		for (int x = offsetX; x < offsetX + 16; x++)
		{
			for (int z = offsetZ; z < offsetZ + 16; z++)
			{
				LongArrayList stored = old.getColumnAtRelPos(x, z);
				LongArrayList fresh = source.getColumnAtRelPos(x, z);
				if (stored == null || stored.isEmpty() || fresh == null)
				{
					continue;
				}
				
				// one entry per block, without height and Y, so equal neighbours compare equal
				Arrays.fill(blocks, FullDataPointUtil.EMPTY_DATA_POINT);
				int top = 0;
				for (long point : stored)
				{
					int id = source.mapping.addIfNotPresentAndGetId(
						old.mapping.getBiomeWrapper(FullDataPointUtil.getId(point)),
						old.mapping.getBlockStateWrapper(FullDataPointUtil.getId(point)));
					top = Math.max(top, write(blocks, point, id, held, false));
				}
				for (long point : fresh)
				{
					top = Math.max(top, write(blocks, point, FullDataPointUtil.getId(point), held, true));
				}
				
				LongArrayList merged = new LongArrayList();
				try
				{
					int end = top;
					for (int y = top - 1; y >= 0; y--)
					{
						if (y == 0 || blocks[y - 1] != blocks[y])
						{
							if (blocks[y] != FullDataPointUtil.EMPTY_DATA_POINT)
							{
								long block = blocks[y] - 1;
								merged.add(FullDataPointUtil.encode((int) (block >>> 8), end - y, y,
									(byte) (block & 0xF), (byte) ((block >>> 4) & 0xF)));
							}
							end = y;
						}
					}
					source.setSingleColumn(merged, x, z, EDhApiWorldGenerationStep.LIGHT, compression);
				}
				catch (DataCorruptedException e)
				{
					throw new IllegalStateException("Merging chunk [" + chunk.getChunkPos() + "] with its stored LOD failed", e);
				}
				source.isEmpty = false;
			}
		}
	}
	
	/** Writes the point's blocks that are held ({@code fromChunk}) or not held; @return the point's top */
	private static int write(long[] blocks, long point, int id, BitSet held, boolean fromChunk)
	{
		int bottom = FullDataPointUtil.getBottomY(point);
		int top = Math.min(blocks.length, bottom + FullDataPointUtil.getHeight(point));
		long block = (((long) id << 8) | (FullDataPointUtil.getSkyLight(point) << 4) | FullDataPointUtil.getBlockLight(point)) + 1;
		for (int y = bottom; y < top; y++)
		{
			if (held.get(y) == fromChunk)
			{
				blocks[y] = block;
			}
		}
		return top;
	}
	
}
