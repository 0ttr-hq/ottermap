package com.otterhq.ottermap.core.platform

import com.otterhq.ottermap.core.render.TextureHandle

interface RenderBridge {
    fun uploadTexture(handle: TextureHandle, width: Int, height: Int, argbPixels: IntArray)
    fun destroyTexture(handle: TextureHandle)
}
