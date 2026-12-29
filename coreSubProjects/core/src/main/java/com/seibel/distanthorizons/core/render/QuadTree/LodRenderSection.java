/*
 *    This file is part of the Distant Horizons mod
 *    licensed under the GNU LGPL v3 License.
 *
 *    Copyright (C) 2020 James Seibel
 *
 *    This program is free software: you can redistribute it and/or modify
 *    it under the terms of the GNU Lesser General Public License as published by
 *    the Free Software Foundation, version 3.
 *
 *    This program is distributed in the hope that it will be useful,
 *    but WITHOUT ANY WARRANTY; without even the implied warranty of
 *    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *    GNU Lesser General Public License for more details.
 *
 *    You should have received a copy of the GNU Lesser General Public License
 *    along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.seibel.distanthorizons.core.render.QuadTree;

import com.seibel.distanthorizons.api.enums.rendering.EDhApiTransparency;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.dataObjects.render.ColumnRenderSource;
import com.seibel.distanthorizons.core.dataObjects.render.columnViews.ColumnRenderView;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.ColumnBox;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.ColumnRenderBufferBuilder;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodQuadBuilder;
import com.seibel.distanthorizons.core.dataObjects.transformers.FullDataToRenderDataTransformer;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.file.fullDatafile.V2.FullDataSourceProviderV2;
import com.seibel.distanthorizons.core.level.IDhClientLevel;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.blockPos.DhBlockPos2D;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.pos.VerticalPages;
import com.seibel.distanthorizons.core.render.DhGapFogField;
import com.seibel.distanthorizons.core.util.RenderDataPointUtil;
import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import com.seibel.distanthorizons.core.render.renderer.AbstractDebugWireframeRenderer;
import com.seibel.distanthorizons.core.render.renderer.IDebugRenderable;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.util.ExceptionUtil;
import com.seibel.distanthorizons.core.util.LodUtil;
import com.seibel.distanthorizons.core.util.objects.pooling.PhantomArrayList.PhantomArrayListCheckout;
import com.seibel.distanthorizons.core.util.threading.PriorityTaskPicker;
import com.seibel.distanthorizons.core.util.threading.ThreadPoolUtil;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftClientWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import org.jetbrains.annotations.Nullable;

import javax.annotation.WillNotClose;
import java.awt.*;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A render section represents an area that could be rendered.
 * For more information see {@link LodQuadTree}.
 */
public class LodRenderSection implements IDebugRenderable, AutoCloseable
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static final IMinecraftClientWrapper MC = SingletonInjector.INSTANCE.get(IMinecraftClientWrapper.class);
	private static final AbstractDebugWireframeRenderer DEBUG_RENDERER = SingletonInjector.INSTANCE.get(AbstractDebugWireframeRenderer.class);
	
	
	
	public final long pos;
	
	private final IDhClientLevel clientLevel;
	private final IClientLevelWrapper clientLevelWrapper;
	@WillNotClose
	private final FullDataSourceProviderV2 fullDataSourceProvider;
	private final LodQuadTree quadTree;
	
	
	private boolean renderingEnabled = false;
	/** 
	 * Used when a node goes out of render distance
	 * but isn't removed from the underlying quad tree structure. <br><br>
	 * 
	 * In those cases we should act as if the node was removed
	 * for cached render data caching purposes, but not
	 * for re-creating missing nodes.
	 */
	public boolean renderDataDirty = false;
	public boolean queuedMissingSectionsForRetrieval = false;
	/** the lowest page in the buffer being built (0 in unpaged levels) */
	private int bufferOriginPage = 0;
	
	/** this reference is necessary so we can determine what VBO to render */
	public LodBufferContainer renderBufferContainer; 
	
	
	/** 
	 * Encapsulates everything between pulling data from the database (including neighbors)
	 * up to the point when geometry data is uploaded to the GPU.
	 */
	private final AtomicReference<CompletableFuture<Void>> getAndBuildRenderDataFutureRef = new AtomicReference<>(null);
	
	/** 
	 * used alongside {@link LodRenderSection#getAndBuildRenderDataFutureRef} so we can remove
	 * unnecessary tasks from the executor.
	 */
	private Runnable getAndBuildRenderDataRunnable = null;
	
	
	
	//=============//
	// constructor //
	//=============//
	//region constructor
	
	public LodRenderSection(
			long pos, 
			LodQuadTree quadTree, 
			IDhClientLevel clientLevel, FullDataSourceProviderV2 fullDataSourceProvider)
	{
		this.pos = pos;
		this.quadTree = quadTree;
		this.clientLevel = clientLevel;
		this.clientLevelWrapper = clientLevel.getClientLevelWrapper();
		this.fullDataSourceProvider = fullDataSourceProvider;
		
		DEBUG_RENDERER.register(this, Config.Client.Advanced.Debugging.DebugWireframe.showRenderSectionStatus);
	}
	
	//endregion constructor
	
	
	
	//======================================//
	// render data generation and uploading //
	//======================================//
	//region render data uploading
	
	/** @return true if the upload started, false if it wasn't able to for any reason */
	public synchronized boolean uploadRenderDataToGpuAsync()
	{
		if (this.getAndBuildRenderDataFutureRef.get() != null)
		{
			// don't accidentally queue multiple uploads at the same time
			return false;
		}
		
		PriorityTaskPicker.Executor executor = ThreadPoolUtil.getRenderLoadingExecutor();
		if (executor == null || executor.isTerminated())
		{
			return false;
		}
		
		CompletableFuture<Void> future = new CompletableFuture<>();
		future.handle((voidObj, throwable) ->
		{
			// the task is done, we don't need to track these anymore
			this.getAndBuildRenderDataFutureRef.compareAndSet(future, null);
			this.getAndBuildRenderDataRunnable = null;
			
			return null;
		});
		
		try
		{
			// shouldn't happen since this method is synchronized, but just in case
			// make sure we only ever start one upload task
			if (!this.getAndBuildRenderDataFutureRef.compareAndSet(null, future))
			{
				CompletableFuture<Void> oldFuture = this.getAndBuildRenderDataFutureRef.get();
				LodUtil.assertTrue(oldFuture != null, "Concurrency error");
				return true;
			}
			
			
			this.getAndBuildRenderDataRunnable = () ->
			{
				try
				{
					// build LOD data on a DH thread
					try (LodQuadBuilder lodQuadBuilder = this.getAndBuildRenderData())
					{
						if (lodQuadBuilder == null)
						{
							future.complete(null);
							return;
						}
						
						// 3 because that's generally the max needed
						PhantomArrayListCheckout opaqueCheckout = LodQuadBuilder.ARRAY_LIST_POOL.checkoutByteBuffers(3);
						PhantomArrayListCheckout transparentCheckout = LodQuadBuilder.ARRAY_LIST_POOL.checkoutByteBuffers(3);
						
						// create CPU vertex buffers
						ArrayList<ByteBuffer> opaqueBuffers = lodQuadBuilder.makeOpaqueVertexBuffers(opaqueCheckout);
						ArrayList<ByteBuffer> transparentBuffers = lodQuadBuilder.makeTransparentVertexBuffers(transparentCheckout);
						
						// uploading will primarily happen on the render thread
						this.uploadToGpuAsync(future, opaqueBuffers, transparentBuffers)
							// Join is used to prevent queuing up potentially thousands of
							// upload tasks (each requiring their own staging buffer)
							// causing an explosion of pooled memory use.
							// This may slow down loading times slightly,
							// but in James' testing CPU usage was still quite high
							// so it shouldn't be a big speed loss for the lower memory cost.
							.join();
						{
							opaqueCheckout.close();
							transparentCheckout.close();
							
							// the future is passed in separately (IE not using the local var) 
							// to prevent any possible race condition null pointers
							future.complete(null);
						}
					}
				}
				catch (Exception e)
				{
					LOGGER.error("Unexpected issue creating render data for pos: ["+DhSectionPos.toString(this.pos)+"], error: ["+e.getMessage()+"].", e);
					future.completeExceptionally(e);
				}
			};
			executor.execute(this.getAndBuildRenderDataRunnable);
			
			return true;
		}
		catch (RejectedExecutionException ignore)
		{
			future.complete(null);
			
			/* the thread pool was probably shut down because it's size is being changed, just wait a sec and it should be back */
			return false;
		}
	}
	
	
	//=======================//
	// Get LOD ID data       //
	// and build render data //
	//=======================//
	//region
	
	@Nullable
	private synchronized LodQuadBuilder getAndBuildRenderData()
	{
		boolean enableTransparency = Config.Client.Advanced.Graphics.Quality.transparency.get() == EDhApiTransparency.COMPLETE;
		LongOpenHashSet gapCollector = new LongOpenHashSet();
		Long2LongOpenHashMap chunkBoundsCollector = new Long2LongOpenHashMap();
		chunkBoundsCollector.defaultReturnValue(Long.MIN_VALUE);
		
		if (!VerticalPages.isPaged(this.clientLevelWrapper))
		{
			this.bufferOriginPage = 0;
			LodQuadBuilder builder = this.addRenderData(
				LodQuadBuilder.getBuilder(enableTransparency, this.clientLevelWrapper), this.pos,
				gapCollector, chunkBoundsCollector);
			if (builder != null)
			{
				this.publishSectionGapData(gapCollector, chunkBoundsCollector);
			}
			return builder;
		}
		
		// every page with data within the view distance above and below the camera goes into the one buffer
		int cameraY = MC.getPlayerBlockPos().getY();
		int reach = this.quadTree.verticalViewDistanceInBlocks();
		int firstPage = VerticalPages.pageOf(this.clientLevelWrapper, cameraY - reach);
		IntArrayList pages = this.fullDataSourceProvider.repo.getExistingPages(
			this.pos, firstPage, VerticalPages.pageOf(this.clientLevelWrapper, cameraY + reach));
		
		this.bufferOriginPage = pages.isEmpty() ? firstPage : pages.getInt(0);
		LodQuadBuilder lodQuadBuilder = LodQuadBuilder.getBuilder(enableTransparency, this.clientLevelWrapper);
		for (int i = 0; i < pages.size(); i++)
		{
			int page = pages.getInt(i);
			lodQuadBuilder.setPage(page * VerticalPages.PAGE_HEIGHT, this.bufferOriginPage * VerticalPages.PAGE_HEIGHT);
			if (this.addRenderData(lodQuadBuilder, DhSectionPos.withPageY(this.pos, page), gapCollector, chunkBoundsCollector) == null)
			{
				// the builder is reused per thread, don't leave the earlier pages' quads in it
				lodQuadBuilder.close();
				return null;
			}
		}
		this.publishSectionGapData(gapCollector, chunkBoundsCollector);
		return lodQuadBuilder;
	}
	
	private void publishSectionGapData(LongOpenHashSet gapCollector, Long2LongOpenHashMap chunkBoundsCollector)
	{
		if (this.clientLevelWrapper.getDimensionType().isTheEnd())
		{
			DhGapFogField.INSTANCE.updateSection(this.clientLevelWrapper.getDhIdentifier(), this.pos, DhGapFogField.SectionGapData.EMPTY);
			return;
		}
		long[] gaps = gapCollector.toLongArray();
		int cCount = chunkBoundsCollector.size();
		long[] cKeys = new long[cCount];
		long[] cY = new long[cCount];
		int idx = 0;
		for (it.unimi.dsi.fastutil.objects.ObjectIterator<it.unimi.dsi.fastutil.longs.Long2LongMap.Entry> it = chunkBoundsCollector.long2LongEntrySet().fastIterator(); it.hasNext(); )
		{
			it.unimi.dsi.fastutil.longs.Long2LongMap.Entry e = it.next();
			cKeys[idx] = e.getLongKey();
			cY[idx] = e.getLongValue();
			idx++;
		}
		DhGapFogField.INSTANCE.updateSection(
			this.clientLevelWrapper.getDhIdentifier(), this.pos,
			new DhGapFogField.SectionGapData(gaps, cKeys, cY));
	}
	
	/** Adds one page's quads to the builder, null if they couldn't be made. */
	@Nullable
	private LodQuadBuilder addRenderData(
		LodQuadBuilder lodQuadBuilder, long pagePos,
		LongOpenHashSet gapCollector, Long2LongOpenHashMap chunkBoundsCollector)
	{
		try (ColumnRenderSource thisRenderSource = this.getRenderSourceForPos(pagePos, null))
		{
			if (thisRenderSource == null)
			{
				// nothing needs to be rendered
				return null;
			}
			
			
			// get the adjacent positions
			try (ColumnRenderSource northRenderSource = this.getRenderSourceForPos(pagePos, EDhDirection.NORTH);
				ColumnRenderSource southRenderSource = this.getRenderSourceForPos(pagePos, EDhDirection.SOUTH);
				ColumnRenderSource eastRenderSource = this.getRenderSourceForPos(pagePos, EDhDirection.EAST);
				ColumnRenderSource westRenderSource = this.getRenderSourceForPos(pagePos, EDhDirection.WEST))
			{
				ColumnRenderSource[] adjacentRenderSections = new ColumnRenderSource[EDhDirection.CARDINAL_COMPASS.length];
				adjacentRenderSections[EDhDirection.NORTH.compassIndex] = northRenderSource;
				adjacentRenderSections[EDhDirection.SOUTH.compassIndex] = southRenderSource;
				adjacentRenderSections[EDhDirection.EAST.compassIndex] = eastRenderSource;
				adjacentRenderSections[EDhDirection.WEST.compassIndex] = westRenderSource;

				boolean[] adjIsSameDetailLevel = new boolean[EDhDirection.CARDINAL_COMPASS.length];
				adjIsSameDetailLevel[EDhDirection.NORTH.compassIndex] = this.isAdjacentPosSameDetailLevel(EDhDirection.NORTH);
				adjIsSameDetailLevel[EDhDirection.SOUTH.compassIndex] = this.isAdjacentPosSameDetailLevel(EDhDirection.SOUTH);
				adjIsSameDetailLevel[EDhDirection.EAST.compassIndex] = this.isAdjacentPosSameDetailLevel(EDhDirection.EAST);
				adjIsSameDetailLevel[EDhDirection.WEST.compassIndex] = this.isAdjacentPosSameDetailLevel(EDhDirection.WEST);

				ColumnRenderBufferBuilder.CutEdgeField cutEdgeField = this.computePaddedCutEdgeField(thisRenderSource, pagePos);
				this.collectPageGapData(thisRenderSource, pagePos, cutEdgeField, gapCollector, chunkBoundsCollector);
				
				// the render sources are only needed by this synchronous method,
				// then they can be closed
				ColumnRenderBufferBuilder.makeLodRenderData(lodQuadBuilder, thisRenderSource, this.clientLevelWrapper, adjacentRenderSections, adjIsSameDetailLevel, cutEdgeField);
				return lodQuadBuilder;
			}
			catch (Exception e)
			{
				LOGGER.error("Unexpected error while loading LodRenderSection [" + DhSectionPos.toString(this.pos) + "] adjacent data, Error: [" + e.getMessage() + "].", e);
			}
		}
		catch (Exception e)
		{
			LOGGER.error("Unexpected error while loading LodRenderSection ["+DhSectionPos.toString(this.pos)+"], Error: [" + e.getMessage() + "].", e);
		}
		
		return null;
	}
	
	/**
	 * Records occupied 16x16 chunk Y-bounds and 3D 16x16x16 void sections directly touching
	 * exposed cross-section edges on this page for MaxY-style volumetric 3D GapFog.
	 */
	private void collectPageGapData(
		ColumnRenderSource thisRenderSource, long pagePos,
		@Nullable ColumnRenderBufferBuilder.CutEdgeField cutEdgeField,
		LongOpenHashSet gapCollector, Long2LongOpenHashMap chunkBoundsCollector)
	{
		if (this.clientLevelWrapper.getDimensionType().isTheEnd())
		{
			return;
		}
		final int w = ColumnRenderSource.WIDTH;
		final byte thisDetail = DhSectionPos.getDetailLevel(this.pos);
		final byte dataDetail = (byte) (thisDetail - DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL);
		final int stepBlocks = DhSectionPos.getDetailLevelWidthInBlocks(dataDetail);
		final int baseWorldX = DhSectionPos.getMinCornerBlockX(this.pos);
		final int baseWorldZ = DhSectionPos.getMinCornerBlockZ(this.pos);
		final int pageMinY = VerticalPages.isPaged(this.clientLevelWrapper)
			? VerticalPages.minY(this.clientLevelWrapper, pagePos)
			: this.clientLevelWrapper.getMinHeight();
		final boolean @Nullable [] occupiedRing = (cutEdgeField != null) ? cutEdgeField.occupiedRing : null;
		final int occRing = w + 2;
		
		try (ColumnRenderView colView = ColumnRenderView.getPooled())
		{
			for (int lx = 0; lx < w; lx++)
			{
				int wx0 = baseWorldX + lx * stepBlocks;
				int cx0 = wx0 >> 4;
				int cx1 = (wx0 + stepBlocks - 1) >> 4;
				for (int lz = 0; lz < w; lz++)
				{
					thisRenderSource.populateColumnView(colView, lx, lz);
					if (colView.size == 0
						|| !RenderDataPointUtil.doesDataPointExist(colView.get(0))
						|| RenderDataPointUtil.hasZeroHeight(colView.get(0)))
					{
						continue;
					}
					
					// Datapoints are ordered top-down (index 0 = highest)
					int colMaxY = pageMinY + RenderDataPointUtil.getYMax(colView.get(0));
					int colMinY = pageMinY + RenderDataPointUtil.getYMin(colView.get(0));
					for (int i = 1; i < colView.size; i++)
					{
						long dp = colView.get(i);
						if (!RenderDataPointUtil.doesDataPointExist(dp) || RenderDataPointUtil.hasZeroHeight(dp))
						{
							break;
						}
						int yMin = pageMinY + RenderDataPointUtil.getYMin(dp);
						if (yMin < colMinY)
						{
							colMinY = yMin;
						}
					}
					
					int wz0 = baseWorldZ + lz * stepBlocks;
					int cz0 = wz0 >> 4;
					int cz1 = (wz0 + stepBlocks - 1) >> 4;
					for (int cx = cx0; cx <= cx1; cx++)
					{
						for (int cz = cz0; cz <= cz1; cz++)
						{
							long ck = DhGapFogField.packChunk(cx, cz);
							long prev = chunkBoundsCollector.get(ck);
							if (prev == Long.MIN_VALUE)
							{
								chunkBoundsCollector.put(ck, DhGapFogField.packMinMaxY(colMinY, colMaxY));
							}
							else
							{
								int mn = Math.min(DhGapFogField.unpackMinY(prev), colMinY);
								int mx = Math.max(DhGapFogField.unpackMaxY(prev), colMaxY);
								chunkBoundsCollector.put(ck, DhGapFogField.packMinMaxY(mn, mx));
							}
						}
					}
					
					if (occupiedRing == null)
					{
						continue;
					}
					
					// If any of the 4 cardinal neighbors is a true cut void, seed that adjacent 16x16x16 void column
					int syMin = Math.floorDiv(colMinY, 16);
					int syMax = Math.floorDiv(Math.max(colMinY, colMaxY - 1), 16);
					for (EDhDirection dir : EDhDirection.CARDINAL_COMPASS)
					{
						int rx = lx + 1 + dir.normal.x;
						int rz = lz + 1 + dir.normal.z;
						if (!occupiedRing[rx * occRing + rz])
						{
							int voidWx = wx0 + dir.normal.x * stepBlocks;
							int voidWz = wz0 + dir.normal.z * stepBlocks;
							int vcx0 = voidWx >> 4;
							int vcx1 = (voidWx + stepBlocks - 1) >> 4;
							int vcz0 = voidWz >> 4;
							int vcz1 = (voidWz + stepBlocks - 1) >> 4;
							for (int vx = vcx0; vx <= vcx1; vx++)
							{
								for (int vz = vcz0; vz <= vcz1; vz++)
								{
									for (int sy = syMin; sy <= syMax; sy++)
									{
										gapCollector.add(DhGapFogField.packSection(vx, sy, vz));
									}
								}
							}
						}
					}
				}
			}
		}
	}
	/** 
	 * async is done so each thread can run without waiting on others 
	 * @param direction the direction to load relative to the given position, null will return the given position
	 */
	private ColumnRenderSource getRenderSourceForPos(long pos, @Nullable EDhDirection direction) 
	{
		if (direction != null)
		{
			pos = DhSectionPos.getAdjacentPos(pos, direction);
		}
		final long finalPos = pos;
		
		
		try (FullDataSourceV2 fullDataSource =
			// no direction means get the center LOD		
			(direction == null)
				? this.fullDataSourceProvider.get(finalPos)
				: this.fullDataSourceProvider.getAdjForDirection(finalPos, direction.opposite()))
		{
			ColumnRenderSource columnRenderSource = FullDataToRenderDataTransformer.transformFullDataToRenderSource(fullDataSource, this.clientLevelWrapper);
			return columnRenderSource;
		}
		catch (Exception e)
		{
			LOGGER.error("Unexpected issue creating render data for pos: ["+DhSectionPos.toString(finalPos)+"], error: ["+e.getMessage()+"].", e);
			return null;
		}
	}
	private boolean isAdjacentPosSameDetailLevel(EDhDirection direction)
	{
		long adjPos = DhSectionPos.getAdjacentPos(this.pos, direction);
		byte detailLevel = this.quadTree.calcExpectedDetailLevel(new DhBlockPos2D(MC.getPlayerBlockPos()), adjPos);
		detailLevel += DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL;
		return detailLevel == DhSectionPos.getDetailLevel(this.pos);
	}
	
	/**
	 * Builds a seamless 3x3-padded 2D chamfer distance field across this section and its 8 surrounding
	 * cardinal + diagonal neighbors (out to {@link ColumnBox#CROSS_FOG_TOP_BLOCKS} blocks beyond each border).
	 * Because adjacent sections compute the exact same padded neighborhood, cut-fog distances match
	 * bit-for-bit across all 64x64 section seams, 90-degree concave staircase corners, and sub-section
	 * 16-block chunk steps. Returns {@code null} on interior sections with no nearby cut edges (fast path).
	 */
	@Nullable
	private ColumnRenderBufferBuilder.CutEdgeField computePaddedCutEdgeField(ColumnRenderSource thisRenderSource, long pagePos)
	{
		if (this.clientLevelWrapper.getDimensionType().isTheEnd())
		{
			return null;
		}
		
		final int w = ColumnRenderSource.WIDTH;
		final byte thisDetail = DhSectionPos.getDetailLevel(this.pos);
		final byte dataDetail = (byte) (thisDetail - DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL);
		final int stepBlocks = DhSectionPos.getDetailLevelWidthInBlocks(dataDetail);
		final int pad = Math.min(w, (int) Math.ceil(ColumnBox.CROSS_FOG_TOP_BLOCKS / (float) stepBlocks));
		final int gridW = w + 2 * pad;
		
		final int secX = DhSectionPos.getX(this.pos);
		final int secZ = DhSectionPos.getZ(this.pos);
		final int baseWorldX = DhSectionPos.getMinCornerBlockX(this.pos);
		final int baseWorldZ = DhSectionPos.getMinCornerBlockZ(this.pos);
		final boolean isPaged = VerticalPages.isPaged(this.clientLevelWrapper);
		final int pageY = isPaged ? DhSectionPos.getPageY(pagePos) : 0;
		final int pageMinY = isPaged ? VerticalPages.minY(this.clientLevelWrapper, pagePos) : this.clientLevelWrapper.getMinHeight();
		final int pageMaxY = isPaged
			? (pageMinY + VerticalPages.PAGE_HEIGHT - 1)
			: (this.clientLevelWrapper.getMinHeight() + this.clientLevelWrapper.getMaxHeight() - 1);
		final byte maxParentDetail = (byte) Math.min(this.quadTree.treeRootDetailLevel, thisDetail + 2);
		
		boolean[] occupied = new boolean[gridW * gridW];
		boolean anyEmpty = false;
		
		ByteArrayList steps = new ByteArrayList(w * w);
		ByteArrayList auxSteps = new ByteArrayList(w * w);
		
		try (ColumnRenderView checkView = ColumnRenderView.getPooled())
		{
			for (int ox = -1; ox <= 1; ox++)
			{
				int lxStart = (ox == -1) ? (w - pad) : 0;
				int lxEnd = (ox == 1) ? pad : w;
				int gxOff = pad + ox * w;
				
				for (int oz = -1; oz <= 1; oz++)
				{
					int lzStart = (oz == -1) ? (w - pad) : 0;
					int lzEnd = (oz == 1) ? pad : w;
					int gzOff = pad + oz * w;
					
					long tileBasePos = (ox == 0 && oz == 0)
						? this.pos
						: DhSectionPos.encode(thisDetail, secX + ox, secZ + oz);
					
					int missingCount = 0;
					
					if (ox == 0 && oz == 0)
					{
						// Center tile: use actual render columns on this page (plus pageY - 1 in paged worlds
						// so a mountain peak on pageY above lower terrain on pageY - 1 is not treated as a cut).
						steps.clear();
						if (isPaged && pageY > 0)
						{
							this.fullDataSourceProvider.repo.getColumnGenerationStepForPos(
								DhSectionPos.withPageY(this.pos, pageY - 1), steps);
						}
						boolean hasBelowPageSteps = steps.size() == w * w;
						for (int lx = lxStart; lx < lxEnd; lx++)
						{
							int gxRow = (gxOff + lx) * gridW;
							for (int lz = lzStart; lz < lzEnd; lz++)
							{
								thisRenderSource.populateColumnView(checkView, lx, lz);
								boolean has = (checkView.size > 0
									&& RenderDataPointUtil.doesDataPointExist(checkView.get(0))
									&& !RenderDataPointUtil.hasZeroHeight(checkView.get(0)))
									|| (hasBelowPageSteps && steps.getByte(FullDataSourceV2.relativePosToIndex(lx, lz)) != EDhApiWorldGenerationStep.EMPTY.value);
								if (has)
								{
									occupied[gxRow + gzOff + lz] = true;
								}
								else
								{
									missingCount++;
								}
							}
						}
					}
					else
					{
						// Neighbor tile (cardinal or diagonal): query this exact pageY (and pageY - 1 for
						// mountain-to-valley VerticalPages transitions; never fall back to Page 0 bedrock
						// so exposed underground page walls below surface-only sections still fog cleanly).
						missingCount = (lxEnd - lxStart) * (lzEnd - lzStart);
						int minCheckPage = (isPaged && pageY > 0) ? (pageY - 1) : pageY;
						for (int checkPage = pageY; checkPage >= minCheckPage && missingCount > 0; checkPage--)
						{
							long tilePagePos = isPaged ? DhSectionPos.withPageY(tileBasePos, checkPage) : tileBasePos;
							steps.clear();
							this.fullDataSourceProvider.repo.getColumnGenerationStepForPos(tilePagePos, steps);
							if (steps.size() == w * w)
							{
								for (int lx = lxStart; lx < lxEnd; lx++)
								{
									int gxRow = (gxOff + lx) * gridW;
									for (int lz = lzStart; lz < lzEnd; lz++)
									{
										int cellIdx = gxRow + gzOff + lz;
										if (occupied[cellIdx]) continue;
										if (steps.getByte(FullDataSourceV2.relativePosToIndex(lx, lz)) != EDhApiWorldGenerationStep.EMPTY.value)
										{
											occupied[cellIdx] = true;
											missingCount--;
										}
									}
								}
							}
						}
						
						// Coarser ancestor LODs (normal LOD-to-LOD transitions, capped at +2 detail levels)
						if (missingCount > 0)
						{
							long parent = DhSectionPos.getParentPos(tileBasePos);
							while (missingCount > 0 && DhSectionPos.getDetailLevel(parent) <= maxParentDetail)
							{
								int pMinX = DhSectionPos.getMinCornerBlockX(parent);
								int pMinZ = DhSectionPos.getMinCornerBlockZ(parent);
								int pStep = DhSectionPos.getDetailLevelWidthInBlocks((byte) (DhSectionPos.getDetailLevel(parent) - DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL));
								for (int checkPage = pageY; checkPage >= minCheckPage && missingCount > 0; checkPage--)
								{
									long parentPagePos = isPaged ? DhSectionPos.withPageY(parent, checkPage) : parent;
									auxSteps.clear();
									this.fullDataSourceProvider.repo.getColumnGenerationStepForPos(parentPagePos, auxSteps);
									if (auxSteps.size() == w * w)
									{
										for (int lx = lxStart; lx < lxEnd; lx++)
										{
											int gxRow = (gxOff + lx) * gridW;
											int wx = baseWorldX + (ox * w + lx) * stepBlocks;
											int px = Math.floorDiv(wx - pMinX, pStep);
											if (px < 0 || px >= w) continue;
											for (int lz = lzStart; lz < lzEnd; lz++)
											{
												int cellIdx = gxRow + gzOff + lz;
												if (occupied[cellIdx]) continue;
												int wz = baseWorldZ + (oz * w + lz) * stepBlocks;
												int pz = Math.floorDiv(wz - pMinZ, pStep);
												if (pz >= 0 && pz < w
													&& auxSteps.getByte(FullDataSourceV2.relativePosToIndex(px, pz)) != EDhApiWorldGenerationStep.EMPTY.value)
												{
													occupied[cellIdx] = true;
													missingCount--;
												}
											}
										}
									}
								}
								parent = DhSectionPos.getParentPos(parent);
							}
						}
						
						// Finer child LODs (normal LOD-to-LOD transitions)
						if (missingCount > 0 && thisDetail > DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL)
						{
							int half = w / 2;
							for (int childIdx = 0; childIdx < 4 && missingCount > 0; childIdx++)
							{
								int cxHalf = (childIdx & 1) * half;
								int czHalf = ((childIdx & 2) >> 1) * half;
								int subLxStart = Math.max(lxStart, cxHalf);
								int subLxEnd = Math.min(lxEnd, cxHalf + half);
								int subLzStart = Math.max(lzStart, czHalf);
								int subLzEnd = Math.min(lzEnd, czHalf + half);
								if (subLxStart >= subLxEnd || subLzStart >= subLzEnd)
								{
									continue;
								}
								long childBasePos = DhSectionPos.getChildByIndex(tileBasePos, childIdx);
								for (int checkPage = pageY; checkPage >= minCheckPage && missingCount > 0; checkPage--)
								{
									long childPagePos = isPaged ? DhSectionPos.withPageY(childBasePos, checkPage) : childBasePos;
									auxSteps.clear();
									this.fullDataSourceProvider.repo.getColumnGenerationStepForPos(childPagePos, auxSteps);
									if (auxSteps.size() == w * w)
									{
										for (int lx = subLxStart; lx < subLxEnd; lx++)
										{
											int gxRow = (gxOff + lx) * gridW;
											int c2x = (lx - cxHalf) * 2;
											for (int lz = subLzStart; lz < subLzEnd; lz++)
											{
												int cellIdx = gxRow + gzOff + lz;
												if (occupied[cellIdx]) continue;
												int c2z = (lz - czHalf) * 2;
												if (auxSteps.getByte(FullDataSourceV2.relativePosToIndex(c2x, c2z)) != EDhApiWorldGenerationStep.EMPTY.value
													|| auxSteps.getByte(FullDataSourceV2.relativePosToIndex(c2x + 1, c2z)) != EDhApiWorldGenerationStep.EMPTY.value
													|| auxSteps.getByte(FullDataSourceV2.relativePosToIndex(c2x, c2z + 1)) != EDhApiWorldGenerationStep.EMPTY.value
													|| auxSteps.getByte(FullDataSourceV2.relativePosToIndex(c2x + 1, c2z + 1)) != EDhApiWorldGenerationStep.EMPTY.value)
												{
													occupied[cellIdx] = true;
													missingCount--;
												}
											}
										}
									}
								}
							}
						}
					}
					
					// Loaded vanilla chunks with non-air blocks in this page's Y range (normal DH-to-Vanilla handoff)
					if (missingCount > 0)
					{
						for (int lx = lxStart; lx < lxEnd; lx++)
						{
							int gxRow = (gxOff + lx) * gridW;
							int wx = baseWorldX + (ox * w + lx) * stepBlocks;
							for (int lz = lzStart; lz < lzEnd; lz++)
							{
								int cellIdx = gxRow + gzOff + lz;
								if (occupied[cellIdx]) continue;
								int wz = baseWorldZ + (oz * w + lz) * stepBlocks;
								if (ColumnRenderBufferBuilder.isNeighborChunkLoadedInVanilla(
									this.clientLevelWrapper, wx, wz, stepBlocks, pageMinY, pageMaxY))
								{
									occupied[cellIdx] = true;
									missingCount--;
								}
							}
						}
					}
					
					if (missingCount > 0)
					{
						anyEmpty = true;
					}
				}
			}
		}
		
		if (!anyEmpty)
		{
			return null;
		}
		
		// Seed all 4 corner vertices of every empty cell to 0.0f: handles cardinal cut edges,
		// 90-degree concave diagonal corners, and sub-section 16-block chunk steps identically.
		final int vGrid = gridW + 1;
		float[] vDist = new float[vGrid * vGrid];
		Arrays.fill(vDist, ColumnBox.CROSS_FOG_TOP_BLOCKS);
		for (int gx = 0; gx < gridW; gx++)
		{
			int gRow = gx * gridW;
			int vRow = gx * vGrid;
			int vRowNext = (gx + 1) * vGrid;
			for (int gz = 0; gz < gridW; gz++)
			{
				if (!occupied[gRow + gz])
				{
					vDist[vRow + gz] = 0.0f;
					vDist[vRow + gz + 1] = 0.0f;
					vDist[vRowNext + gz] = 0.0f;
					vDist[vRowNext + gz + 1] = 0.0f;
				}
			}
		}
		
		// Two-pass 2D chamfer distance transform over the padded grid (world blocks)
		float step = (float) stepBlocks;
		float diag = step * 1.41421356f;
		for (int x = 0; x < vGrid; x++)
		{
			int row = x * vGrid;
			for (int z = 0; z < vGrid; z++)
			{
				float d = vDist[row + z];
				if (d == 0.0f) continue;
				if (x > 0) d = Math.min(d, vDist[(x - 1) * vGrid + z] + step);
				if (z > 0) d = Math.min(d, vDist[row + (z - 1)] + step);
				if (x > 0 && z > 0) d = Math.min(d, vDist[(x - 1) * vGrid + (z - 1)] + diag);
				if (x > 0 && z + 1 < vGrid) d = Math.min(d, vDist[(x - 1) * vGrid + (z + 1)] + diag);
				vDist[row + z] = d;
			}
		}
		for (int x = vGrid - 1; x >= 0; x--)
		{
			int row = x * vGrid;
			for (int z = vGrid - 1; z >= 0; z--)
			{
				float d = vDist[row + z];
				if (d == 0.0f) continue;
				if (x + 1 < vGrid) d = Math.min(d, vDist[(x + 1) * vGrid + z] + step);
				if (z + 1 < vGrid) d = Math.min(d, vDist[row + (z + 1)] + step);
				if (x + 1 < vGrid && z + 1 < vGrid) d = Math.min(d, vDist[(x + 1) * vGrid + (z + 1)] + diag);
				if (x + 1 < vGrid && z > 0) d = Math.min(d, vDist[(x + 1) * vGrid + (z - 1)] + diag);
				vDist[row + z] = d;
			}
		}
		
		// Extract the center 65x65 corner distances + 66x66 occupancy ring for this section
		final int outVGrid = w + 1;
		float[] cornerEdgeDist = new float[outVGrid * outVGrid];
		boolean anyCornerFog = false;
		for (int x = 0; x < outVGrid; x++)
		{
			int srcRow = (pad + x) * vGrid + pad;
			int dstRow = x * outVGrid;
			for (int z = 0; z < outVGrid; z++)
			{
				float d = vDist[srcRow + z];
				cornerEdgeDist[dstRow + z] = d;
				if (d < ColumnBox.CROSS_FOG_TOP_BLOCKS)
				{
					anyCornerFog = true;
				}
			}
		}
		if (!anyCornerFog)
		{
			return null;
		}
		
		final int occRing = w + 2;
		boolean[] occupiedRing = new boolean[occRing * occRing];
		for (int x = 0; x < occRing; x++)
		{
			int srcRow = (pad - 1 + x) * gridW + (pad - 1);
			int dstRow = x * occRing;
			System.arraycopy(occupied, srcRow, occupiedRing, dstRow, occRing);
		}
		return new ColumnRenderBufferBuilder.CutEdgeField(cornerEdgeDist, occupiedRing);
	}
	
	//endregion
	
	
	private synchronized CompletableFuture<LodBufferContainer> uploadToGpuAsync(
		CompletableFuture<Void> parentFuture,
		ArrayList<ByteBuffer> opaqueBuffers,
		ArrayList<ByteBuffer> transparentBuffers)
	{
		CompletableFuture<LodBufferContainer> uploadFuture = LodBufferContainer.tryMakeAndUploadBuffersAsync(
			DhSectionPos.withPageY(this.pos, this.bufferOriginPage), this.clientLevelWrapper, 
			opaqueBuffers, 
			transparentBuffers);
		uploadFuture.whenComplete((bufferContainer, e) ->
		{
			try
			{
				// handle errors and early shutdown
				if (e != null)
				{
					if (!ExceptionUtil.isShutdownException(e))
					{
						LOGGER.error("Unexpected issue uploading buffers for pos: [" + DhSectionPos.toString(this.pos) + "], error: [" + e.getMessage() + "].", e);
					}
					
					if (bufferContainer != null)
					{
						// shouldn't happen, but just in case
						bufferContainer.close();
					}
					return;
				}
				
				// close the old container
				LodBufferContainer oldContainer = this.renderBufferContainer;
				this.renderBufferContainer = bufferContainer.buffersUploaded ? bufferContainer : null;
				if (oldContainer != null)
				{
					oldContainer.close();
				}
				
				// upload complete
				this.renderDataDirty = false;
				
				
				if (parentFuture.isCancelled())
				{
					// if the parent future was canceled that likely means
					// this LodRenderSection was closed before this point,
					// meaning this buffer will become homeless, 
					// so we need to clean it up here
					bufferContainer.close();
				}
			}
			catch (Exception finishEx)
			{
				LOGGER.error("Unexpected buffer finish exception: ["+finishEx.getMessage()+"]", finishEx);
			}
		});
		
		return uploadFuture;
	}
	
	//endregion render data uploading
	
	
	
	//=================//
	// rendering state //
	//=================//
	//region
	
	public boolean canRender() { return this.renderBufferContainer != null; }
	public boolean gpuUploadComplete() 
	{ 
		return this.renderBufferContainer != null
			// render dirty is here so we can trigger new GPU uploads
			// even if the render data is present
			&& !this.renderDataDirty; 
	}
	
	public boolean getRenderingEnabled() { return this.renderingEnabled; }
	public void setRenderingEnabled(boolean enabled)
	{
		this.renderingEnabled = enabled;
		DhGapFogField.INSTANCE.setSectionEnabled(this.clientLevelWrapper.getDhIdentifier(), this.pos, enabled);
	}
	
	public boolean gpuUploadInProgress() { return this.getAndBuildRenderDataFutureRef.get() != null; }
	
	//endregion
	
	
	
	//==============//
	// base methods //
	//==============//
	//region base methods
	
	@Override
	public void debugRender(AbstractDebugWireframeRenderer debugRenderer)
	{
		Color color = Color.red;
		if (this.renderingEnabled)
		{
			//color = Color.green;
			return;
		}
		else if (this.getAndBuildRenderDataFutureRef.get() != null)
		{
			color = Color.yellow;
		}
		else if (this.canRender())
		{
			//color = Color.cyan;
			return;
		}
		
		int levelMinY = this.clientLevelWrapper.getMinHeight();
		int levelMaxY = this.clientLevelWrapper.getMaxHeight();
		
		// show the wireframe a bit lower than world max height,
		// since most worlds don't render all the way up to the max height
		int levelHeightRange = (levelMaxY - levelMinY);
		int maxY = levelMaxY - (levelHeightRange / 2);
		
		debugRenderer.renderBox(new AbstractDebugWireframeRenderer.Box(this.pos, levelMinY, maxY, 0.01f, color));
	}
	
	@Override
	public String toString()
	{
		return  "pos=[" + DhSectionPos.toString(this.pos) + "] " +
				"enabled=[" + this.getRenderingEnabled() + "] " +
				"canRender=[" + this.canRender() + "] " +	
				"uploading=[" + this.gpuUploadInProgress() + "] "
				;
	}
	
	@Override
	public void close()
	{
		DEBUG_RENDERER.unregister(this, Config.Client.Advanced.Debugging.DebugWireframe.showRenderSectionStatus);
		
		if (Config.Client.Advanced.Debugging.DebugWireframe.showRenderSectionStatus.get())
		{
			// show a particle for the closed section
			DEBUG_RENDERER.makeParticle(
				new AbstractDebugWireframeRenderer.BoxParticle(
					new AbstractDebugWireframeRenderer.Box(this.pos, 128f, 156f, 0.09f, Color.RED.darker()),
					0.5, 32f
				)
			);
		}
		
		
		// render loading is no longer needed
		CompletableFuture<Void> buildFuture = this.getAndBuildRenderDataFutureRef.get();
		if (buildFuture != null)
		{
			// remove the task from our executor if present
			// note: don't cancel the task since that prevents cleanup, we just don't want it to run
			PriorityTaskPicker.Executor renderLoaderExecutor = ThreadPoolUtil.getRenderLoadingExecutor();
			if (renderLoaderExecutor != null 
				&& !renderLoaderExecutor.isTerminated())
			{
				Runnable runnable = this.getAndBuildRenderDataRunnable;
				if (runnable != null)
				{
					renderLoaderExecutor.remove(runnable);
				}
			}
			
			// cancel the future after removing the runnable
			// to make sure the runnable is properly removed
			buildFuture.cancel(true);
		}
		
		
		this.setRenderingEnabled(false);
		DhGapFogField.INSTANCE.removeSection(this.pos);
		if (this.renderBufferContainer != null)
		{
			this.renderBufferContainer.close();
		}
		
	}
	
	//endregion base methods
	
	
	
}
