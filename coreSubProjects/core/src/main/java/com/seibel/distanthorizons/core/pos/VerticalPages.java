package com.seibel.distanthorizons.core.pos;

import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;

/**
 * Levels taller than a data point can describe are cut into vertical pages of {@link #PAGE_HEIGHT} blocks, counted up
 * from the level's bottom. A section's page is part of its position (see {@link DhSectionPos#getPageY}) and heights in
 * its data are relative to the page's bottom. Levels no taller than {@link #MAX_UNPAGED_HEIGHT} are all page 0.
 * <br><br>
 * Page 0 of a section is written whenever the section is generated; other pages only where there is something to draw.
 */
public final class VerticalPages
{
	public static final int PAGE_HEIGHT = 512;
	public static final int MAX_UNPAGED_HEIGHT = 4096;
	
	
	private VerticalPages() { }
	
	
	/** {@link ILevelWrapper#getMaxHeight} is the level's total height */
	public static boolean isPaged(ILevelWrapper level) { return level.getMaxHeight() > MAX_UNPAGED_HEIGHT; }
	
	/** @return the Y that heights in this section's data are relative to */
	public static int minY(ILevelWrapper level, long pos) { return level.getMinHeight() + DhSectionPos.getPageY(pos) * PAGE_HEIGHT; }
	
	/** @return the page holding the given Y, 0 for an unpaged level */
	public static int pageOf(ILevelWrapper level, int y)
	{
		if (!isPaged(level))
		{
			return 0;
		}
		int maxPage = (level.getMaxHeight() - 1) / PAGE_HEIGHT;
		return Math.max(0, Math.min(maxPage, Math.floorDiv(y - level.getMinHeight(), PAGE_HEIGHT)));
	}
}
