package com.otterhq.ottermap.fabric121.render

import com.mojang.blaze3d.platform.NativeImage
import com.otterhq.ottermap.core.platform.RenderBridge
import com.otterhq.ottermap.core.render.TextureHandle
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.resources.ResourceLocation

class TextureStore : RenderBridge {
    private val textures = HashMap<TextureHandle, Entry>()

    override fun uploadTexture(handle: TextureHandle, width: Int, height: Int, argbPixels: IntArray) {
        val textureManager = Minecraft.getInstance().textureManager
        val existing = textures[handle]
        val entry = if (existing != null && existing.width == width && existing.height == height) {
            existing
        } else {
            existing?.let { textureManager.release(it.id) }
            val image = NativeImage(NativeImage.Format.RGBA, width, height, false)
            val texture = DynamicTexture(image)
            val id = ResourceLocation.fromNamespaceAndPath("stitchmap", "dynamic/tex_${handle.id}")
            textureManager.register(id, texture)
            Entry(id, width, height, image, texture).also { textures[handle] = it }
        }

        var idx = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                entry.image.setPixel(x, y, argbPixels[idx++])
            }
        }
        entry.texture.upload()
    }

    override fun destroyTexture(handle: TextureHandle) {
        val entry = textures.remove(handle) ?: return
        Minecraft.getInstance().textureManager.release(entry.id)
    }

    fun get(handle: TextureHandle): ResourceLocation? = textures[handle]?.id

    fun disposeAll() {
        val textureManager = Minecraft.getInstance().textureManager
        textures.values.forEach { textureManager.release(it.id) }
        textures.clear()
    }

    private class Entry(
        val id: ResourceLocation,
        val width: Int,
        val height: Int,
        val image: NativeImage,
        val texture: DynamicTexture
    )

    companion object {
        val MINIMAP_HANDLE = TextureHandle(0L)
    }
}
