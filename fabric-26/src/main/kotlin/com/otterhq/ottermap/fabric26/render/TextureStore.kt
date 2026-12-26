package com.otterhq.ottermap.fabric26.render

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.textures.FilterMode
import com.otterhq.ottermap.core.platform.RenderBridge
import com.otterhq.ottermap.core.render.TextureHandle
import net.minecraft.client.renderer.texture.TextureResources

/**
 * Manages MC 26.4 `TextureResources` dynamic textures uploaded via `RenderSystem` / `CommandEncoder`.
 */
class TextureStore : RenderBridge {
    private val textures = HashMap<TextureHandle, Entry>()

    override fun uploadTexture(handle: TextureHandle, width: Int, height: Int, argbPixels: IntArray) {
        val existing = textures[handle]
        if (existing != null && existing.width == width && existing.height == height) {
            writePixels(existing.image, width, height, argbPixels)
            existing.image.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(), existing.resources.texture())
            return
        }
        existing?.close()
        val image = NativeImage(NativeImage.Format.RGBA, width, height, false)
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        writePixels(image, width, height, argbPixels)
        val resources = TextureResources.from2dImage({ "stitchmap_${handle.id}" }, image, sampler)
        image.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(), resources.texture())
        textures[handle] = Entry(width, height, image, resources)
    }

    override fun destroyTexture(handle: TextureHandle) {
        textures.remove(handle)?.close()
    }

    fun get(handle: TextureHandle): TextureResources? = textures[handle]?.resources

    fun disposeAll() {
        textures.values.forEach { it.close() }
        textures.clear()
    }

    private fun writePixels(image: NativeImage, width: Int, height: Int, argbPixels: IntArray) {
        var idx = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                image.setPixel(x, y, argbPixels[idx++])
            }
        }
    }

    private class Entry(
        val width: Int,
        val height: Int,
        val image: NativeImage,
        val resources: TextureResources
    ) {
        fun close() {
            resources.close()
            image.close()
        }
    }

    companion object {
        val MINIMAP_HANDLE = TextureHandle(-1L)
    }
}
