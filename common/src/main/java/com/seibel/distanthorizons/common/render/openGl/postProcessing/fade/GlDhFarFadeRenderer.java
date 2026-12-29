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

package com.seibel.distanthorizons.common.render.openGl.postProcessing.fade;

import com.seibel.distanthorizons.common.render.openGl.GlDhMetaRenderer;
import com.seibel.distanthorizons.common.wrappers.minecraft.MinecraftGLWrapper;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.render.DhGapFogField;
import com.seibel.distanthorizons.core.render.RenderParams;
import com.seibel.distanthorizons.core.util.math.DhVec3d;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftRenderWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.render.renderPass.IDhFarFadeRenderer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

import static com.seibel.distanthorizons.lwjgl.LWJGLServiceProvider.LWJGL;

import java.nio.ByteBuffer;

/**
 * Handles fading MC and DH together via {@link GlDhFarFadeShader} and {@link GlDhFarFadeApplyShader},
 * and uploads the 3D volumetric {@link DhGapFogField} RG8 distance-field texture for MaxY-style
 * cross-section GapFog ray-marching.
 */
public class GlDhFarFadeRenderer implements IDhFarFadeRenderer
{
	
	public static GlDhFarFadeRenderer INSTANCE = new GlDhFarFadeRenderer();
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	
	private static final IMinecraftRenderWrapper MC_RENDER = SingletonInjector.INSTANCE.get(IMinecraftRenderWrapper.class);
	private static final MinecraftGLWrapper GLMC = MinecraftGLWrapper.INSTANCE;
	private static final float[] GAP_BORDER_COLOR = new float[] { 1.0f, 1.0f, 1.0f, 1.0f };
	
	
	private boolean init = false;
	
	private int width = -1;
	private int height = -1;
	private int fadeFramebuffer = -1;
	
	private int fadeTexture = -1;
	
	private int dhGapFieldTexture = -1;
	
	
	
	//=============//
	// constructor //
	//=============//
	//region
	
	private GlDhFarFadeRenderer() { }
	
	public void init()
	{
		if (this.init) return;
		this.init = true;
		
		GlDhFarFadeShader.INSTANCE.init();
		GlDhFarFadeApplyShader.INSTANCE.init();
	}
	
	private void createFramebuffer(int width, int height)
	{
		if (this.fadeFramebuffer != -1)
		{
			LWJGL.glDeleteFramebuffers(this.fadeFramebuffer);
			this.fadeFramebuffer = -1;
		}
		
		this.fadeFramebuffer = LWJGL.glGenFramebuffers();
		GLMC.glBindFramebuffer(GL30.GL_FRAMEBUFFER, this.fadeFramebuffer);
		
		
		if (this.fadeTexture != -1)
		{
			GLMC.glDeleteTextures(this.fadeTexture);
			this.fadeTexture = -1;
		}
		
		this.fadeTexture = LWJGL.glGenTextures();
		{
			GLMC.glBindTexture(this.fadeTexture);
			LWJGL.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA16, width, height, 0, GL11.GL_RGBA, GL12.GL_UNSIGNED_SHORT_4_4_4_4, (ByteBuffer) null);
			LWJGL.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
			LWJGL.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
			
			// disable mip-mapping since DH is just going to draw straight to the screen
			LWJGL.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
			LWJGL.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
		}
		
		LWJGL.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, this.fadeTexture, 0);
	}
	
	private void uploadGapField3D(DhGapFogField.BuiltFrame frame)
	{
		if (frame == null || frame.data == null)
		{
			return;
		}
		int prevActive = LWJGL.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
		LWJGL.glActiveTexture(GL13.GL_TEXTURE3);
		int prev3D = LWJGL.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
		
		if (this.dhGapFieldTexture == -1)
		{
			this.dhGapFieldTexture = LWJGL.glGenTextures();
			LWJGL.glBindTexture(GL12.GL_TEXTURE_3D, this.dhGapFieldTexture);
			LWJGL.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
			LWJGL.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
			LWJGL.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL13.GL_CLAMP_TO_BORDER);
			LWJGL.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL13.GL_CLAMP_TO_BORDER);
			LWJGL.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL13.GL_CLAMP_TO_BORDER);
			LWJGL.glTexParameterfv(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_BORDER_COLOR, GAP_BORDER_COLOR);
			LWJGL.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
			LWJGL.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
		}
		else
		{
			LWJGL.glBindTexture(GL12.GL_TEXTURE_3D, this.dhGapFieldTexture);
		}
		
		LWJGL.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
		LWJGL.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
		LWJGL.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
		LWJGL.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
		LWJGL.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
		LWJGL.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
		LWJGL.glTexImage3D(
			GL12.GL_TEXTURE_3D, 0, GL30.GL_RG8,
			frame.nx, frame.ny, frame.nz, 0,
			GL30.GL_RG, GL11.GL_UNSIGNED_BYTE, frame.data);
		LWJGL.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
		
		LWJGL.glBindTexture(GL12.GL_TEXTURE_3D, prev3D);
		LWJGL.glActiveTexture(prevActive);
	}
	
	//endregion
	
	
	
	//========//
	// render //
	//========//
	//region
	
	@Override 
	public void render(RenderParams renderParams)
	{
		try
		{
			this.init();
			
			// resize the framebuffer if necessary
			int width = MC_RENDER.getTargetFramebufferViewportWidth();
			int height = MC_RENDER.getTargetFramebufferViewportHeight();
			if (this.width != width || this.height != height)
			{
				this.width = width;
				this.height = height;
				this.createFramebuffer(width, height);
			}
			
			// Update & upload the 3D volumetric GapFog distance field when needed
			String levelId = (renderParams.clientLevelWrapper != null) ? renderParams.clientLevelWrapper.getDhIdentifier() : null;
			DhVec3d camPos = MC_RENDER.getCameraExactPosition();
			DhGapFogField.BuiltFrame gapFrame = DhGapFogField.INSTANCE.pollFrame(levelId, camPos.x, camPos.y, camPos.z);
			if (gapFrame != null)
			{
				this.uploadGapField3D(gapFrame);
			}
			
			GlDhFarFadeShader.INSTANCE.frameBuffer = this.fadeFramebuffer;
			GlDhFarFadeShader.INSTANCE.dhGapFieldTexture = this.dhGapFieldTexture;
			GlDhFarFadeShader.INSTANCE.setProjectionMatrix(renderParams);
			GlDhFarFadeShader.INSTANCE.render(renderParams);
			
			GlDhFarFadeApplyShader.INSTANCE.fadeTexture = this.fadeTexture;
			GlDhFarFadeApplyShader.INSTANCE.readFramebuffer = GlDhFarFadeShader.INSTANCE.frameBuffer;
			GlDhFarFadeApplyShader.INSTANCE.drawFramebuffer = GlDhMetaRenderer.INSTANCE.getActiveFramebufferId();
			GlDhFarFadeApplyShader.INSTANCE.render(renderParams);
		}
		catch (Exception e)
		{
			LOGGER.error("Unexpected error during fade render, error: ["+e.getMessage()+"].", e);
		}
	}
	
	//endregion
	
	
	
}
