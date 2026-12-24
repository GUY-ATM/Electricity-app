package com.electry.myapplication.wallpaper

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14.*
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Private offscreen EGL context. The first GL row is intentionally bitmap row zero. */
internal class VideoSurface : Closeable {
    private val display=eglGetDisplay(EGL_DEFAULT_DISPLAY)
    private var context=EGL_NO_CONTEXT
    private var target=EGL_NO_SURFACE
    private val thread=HandlerThread("WallpaperFrames")
    private lateinit var texture:SurfaceTexture
    lateinit var surface:Surface
        private set
    private val ready=Semaphore(0)
    private val matrix=FloatArray(16)
    private val rgba=ByteBuffer.allocateDirect(172*320*4).order(ByteOrder.nativeOrder())
    val bitmap=Bitmap.createBitmap(172,320,Bitmap.Config.ARGB_8888)
    private val vertices=ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var transform=0
    fun open(e:VideoEdit) {
        check(eglInitialize(display,null,0,null,0))
        val configs=arrayOfNulls<android.opengl.EGLConfig>(1)
        val attr=intArrayOf(EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE)
        check(eglChooseConfig(display,attr,0,configs,0,1,IntArray(1),0))
        context=eglCreateContext(display,configs[0],EGL_NO_CONTEXT,intArrayOf(EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE),0)
        target=eglCreatePbufferSurface(display,configs[0],intArrayOf(EGL_WIDTH,172,EGL_HEIGHT,320,EGL_NONE),0)
        check(target!=EGL_NO_SURFACE && context!=EGL_NO_CONTEXT && eglMakeCurrent(display,target,target,context)) { "无法建立视频渲染缓冲" }
        val program=glCreateProgram()
        fun shader(type:Int,code:String) {
            val id=glCreateShader(type);glShaderSource(id,code);glCompileShader(id)
            val status=IntArray(1);glGetShaderiv(id,GL_COMPILE_STATUS,status,0)
            check(status[0]!=0) { glGetShaderInfoLog(id) }
            glAttachShader(program,id);glDeleteShader(id)
        }
        shader(GL_VERTEX_SHADER,"""
            attribute vec2 pos;
            uniform vec4 rect;
            uniform float wide;
            varying vec2 uv;
            void main(){
                gl_Position=vec4(pos,0.,1.);
                vec2 p=(pos+1.)*vec2(86.,160.);
                if(wide>0.5) p=vec2(320.-p.y,p.x);
                uv=(p-rect.xy)/rect.zw;
            }
        """)
        // Integrate the footprint of each output pixel instead of taking one bilinear tap.
        // 1080p typically uses 3-4 taps per axis; 4K up to 6. No blur when zoomed in.
        val r=e.rect()
        val taps=kotlin.math.ceil(e.src.width.toDouble()/r.width()/2).toInt().coerceIn(1,6)
        shader(GL_FRAGMENT_SHADER,"""#extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES frame;
            uniform mat4 st;
            uniform vec2 pixel;
            varying vec2 uv;
            void main(){
                if(uv.x<0. || uv.y<0. || uv.x>1. || uv.y>1.) gl_FragColor=vec4(0.,0.,0.,1.);
                else {
                    vec3 sum=vec3(0.);
                    for(int y=0;y<$taps;y++) for(int x=0;x<$taps;x++) {
                        vec2 delta=((vec2(float(x),float(y))+.5)/float($taps)-.5)*pixel;
                        vec2 coord=clamp(uv+delta,0.,1.);
                        sum+=texture2D(frame,(st*vec4(coord.x,1.-coord.y,0.,1.)).xy).rgb;
                    }
                    gl_FragColor=vec4(sum/float(${taps*taps}),1.);
                }
            }
        """)
        glLinkProgram(program)
        val linked=IntArray(1);glGetProgramiv(program,GL_LINK_STATUS,linked,0);check(linked[0]!=0){glGetProgramInfoLog(program)}
        glUseProgram(program);glViewport(0,0,172,320)
        val loc=glGetAttribLocation(program,"pos")
        vertices.put(floatArrayOf(-1f,-1f,1f,-1f,-1f,1f,1f,1f)).position(0)
        glEnableVertexAttribArray(loc);glVertexAttribPointer(loc,2,GL_FLOAT,false,0,vertices)
        glUniform2f(glGetUniformLocation(program,"pixel"),1f/r.width(),1f/r.height())
        glUniform4f(glGetUniformLocation(program,"rect"),r.left,r.top,r.width(),r.height())
        glUniform1f(glGetUniformLocation(program,"wide"),if(e.wide) 1f else 0f)
        transform=glGetUniformLocation(program,"st")
        val name=IntArray(1);glGenTextures(1,name,0);glBindTexture(GL_TEXTURE_EXTERNAL_OES,name[0])
        for(p in intArrayOf(GL_TEXTURE_MIN_FILTER,GL_TEXTURE_MAG_FILTER)) glTexParameteri(GL_TEXTURE_EXTERNAL_OES,p,GL_LINEAR)
        for(p in intArrayOf(GL_TEXTURE_WRAP_S,GL_TEXTURE_WRAP_T)) glTexParameteri(GL_TEXTURE_EXTERNAL_OES,p,GL_CLAMP_TO_EDGE)
        thread.start();texture=SurfaceTexture(name[0]);texture.setOnFrameAvailableListener({ready.release()},Handler(thread.looper))
        surface=Surface(texture)
    }
    fun read():Bitmap {
        check(ready.tryAcquire(3,TimeUnit.SECONDS)) { "等待视频画面超时" }
        texture.updateTexImage();texture.getTransformMatrix(matrix)
        glUniformMatrix4fv(transform,1,false,matrix,0);glDrawArrays(GL_TRIANGLE_STRIP,0,4)
        rgba.rewind();glReadPixels(0,0,172,320,GL_RGBA,GL_UNSIGNED_BYTE,rgba)
        check(glGetError()==GL_NO_ERROR) { "视频画面读取失败" }
        rgba.rewind();bitmap.copyPixelsFromBuffer(rgba);return bitmap
    }
    override fun close() {
        if(::surface.isInitialized) surface.release()
        if(::texture.isInitialized) texture.release()
        if(thread.isAlive) thread.quitSafely()
        if(display!=EGL_NO_DISPLAY) {
            eglMakeCurrent(display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT)
            if(target!=EGL_NO_SURFACE) eglDestroySurface(display,target)
            if(context!=EGL_NO_CONTEXT) eglDestroyContext(display,context)
            eglReleaseThread();eglTerminate(display)
        }
        bitmap.recycle()
    }
}
