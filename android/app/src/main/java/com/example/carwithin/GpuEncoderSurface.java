package com.example.carwithin;

import android.graphics.Bitmap;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.opengl.*;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.nio.*;
import java.util.concurrent.atomic.AtomicLong;

/** Sender-thread-only OpenGL upload to the encoder: Bitmap path plus a direct SurfaceTexture path. */
public final class GpuEncoderSurface implements AutoCloseable {
    private final Surface input;
    private final int width,height;
    private EGLDisplay display=EGL14.EGL_NO_DISPLAY;
    private EGLContext context=EGL14.EGL_NO_CONTEXT;
    private EGLSurface window=EGL14.EGL_NO_SURFACE;
    private int program,texture,position,uv,sampler;
    private boolean textureReady;
    private final FloatBuffer vertices=ByteBuffer.allocateDirect(16*4).order(ByteOrder.nativeOrder()).asFloatBuffer();

    // CarLife 视频直接硬解到 SurfaceTexture，再由本上下文采样并送进编码器输入 Surface。
    private SurfaceTexture externalTexture;
    private Surface externalSurface;
    private HandlerThread frameThread;
    private int externalProgram,externalTextureId,externalPosition,externalUv,externalSampler,externalMatrix;
    private final float[] externalTransform=new float[16];
    private final FloatBuffer externalVertices=ByteBuffer.allocateDirect(16*4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final AtomicLong externalAvailable=new AtomicLong();
    private long externalPumped;
    private boolean externalFrame;
    private int externalBufferWidth,externalBufferHeight;

    // 电池卡片仍由 Canvas 画，但只在卡片内容变化时上传一次，再加到视频上面。
    private int overlayTexture;
    private boolean overlayReady;
    private long overlaySerial=Long.MIN_VALUE;

    GpuEncoderSurface(Surface input,int width,int height) {
        this.input=input;this.width=width;this.height=height;
        try {
            display=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] versions=new int[2];
            require(display!=EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display,versions,0,versions,1),"eglInitialize");
            int[] attributes={EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,
                EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,0x3142,1,EGL14.EGL_NONE};
            EGLConfig[] configs=new EGLConfig[1];int[] count=new int[1];
            require(EGL14.eglChooseConfig(display,attributes,0,configs,0,1,count,0) && count[0]>0,"eglChooseConfig(recordable)");
            context=EGL14.eglCreateContext(display,configs[0],EGL14.EGL_NO_CONTEXT,new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE},0);
            require(context!=EGL14.EGL_NO_CONTEXT,"eglCreateContext");
            window=EGL14.eglCreateWindowSurface(display,configs[0],input,new int[]{EGL14.EGL_NONE},0);
            require(window!=EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display,window,window,context),"eglMakeCurrent");
            String vertex="attribute vec2 aPosition;attribute vec2 aUv;varying vec2 vUv;void main(){gl_Position=vec4(aPosition,0.0,1.0);vUv=aUv;}";
            String fragment="precision mediump float;uniform sampler2D uTexture;varying vec2 vUv;void main(){gl_FragColor=texture2D(uTexture,vUv);}";
            int vs=shader(GLES20.GL_VERTEX_SHADER,vertex),fs=0;
            try {
                fs=shader(GLES20.GL_FRAGMENT_SHADER,fragment);
                program=GLES20.glCreateProgram();GLES20.glAttachShader(program,vs);GLES20.glAttachShader(program,fs);GLES20.glLinkProgram(program);
                int[] linked=new int[1];GLES20.glGetProgramiv(program,GLES20.GL_LINK_STATUS,linked,0);
                require(linked[0]!=0,"GL link: "+GLES20.glGetProgramInfoLog(program));
            } finally {GLES20.glDeleteShader(vs);if(fs!=0)GLES20.glDeleteShader(fs);}
            position=GLES20.glGetAttribLocation(program,"aPosition");uv=GLES20.glGetAttribLocation(program,"aUv");
            sampler=GLES20.glGetUniformLocation(program,"uTexture");
            require(position>=0 && uv>=0,"GL attributes");
            int[] names=new int[1];GLES20.glGenTextures(1,names,0);texture=names[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,texture);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
            // Bitmap first row is its top. Flip texture coordinates, not the displayed picture.
            vertices.put(new float[]{-1,-1,0,1, 1,-1,1,1, -1,1,0,0, 1,1,1,0}).position(0);
            checkGl("setup");
        } catch(RuntimeException e){close();throw e;}
    }

    int width(){return width;}
    int height(){return height;}

    /**
     * Creates a SurfaceTexture in this EGL context and returns its producer Surface.
     * Must be called on the sender thread while the GL context is current.
     */
    Surface createExternalSurface(int bufferWidth,int bufferHeight) {
        if (externalSurface!=null) {
            if (bufferWidth!=externalBufferWidth || bufferHeight!=externalBufferHeight) {
                externalTexture.setDefaultBufferSize(bufferWidth,bufferHeight);
                externalBufferWidth=bufferWidth;externalBufferHeight=bufferHeight;
            }
            return externalSurface;
        }
        ensureExternal();
        externalBufferWidth=bufferWidth;externalBufferHeight=bufferHeight;
        frameThread=new HandlerThread("CarWithin-video-frames");
        frameThread.start();
        Handler handler=new Handler(frameThread.getLooper());
        externalTexture=new SurfaceTexture(externalTextureId);
        externalTexture.setDefaultBufferSize(bufferWidth,bufferHeight);
        externalTexture.setOnFrameAvailableListener(texture -> externalAvailable.incrementAndGet(),handler);
        externalSurface=new Surface(externalTexture);
        return externalSurface;
    }

    private void ensureExternal() {
        if (externalProgram!=0) return;
        String vertex="uniform mat4 uTexMatrix;attribute vec2 aPosition;attribute vec2 aUv;varying vec2 vUv;"
            +"void main(){gl_Position=vec4(aPosition,0.0,1.0);vUv=(uTexMatrix*vec4(aUv,0.0,1.0)).xy;}";
        String fragment="#extension GL_OES_EGL_image_external : require\n"
            +"precision mediump float;uniform samplerExternalOES uTexture;varying vec2 vUv;"
            +"void main(){gl_FragColor=texture2D(uTexture,vUv);}";
        int vs=shader(GLES20.GL_VERTEX_SHADER,vertex),fs=0;
        try {
            fs=shader(GLES20.GL_FRAGMENT_SHADER,fragment);
            externalProgram=GLES20.glCreateProgram();
            GLES20.glAttachShader(externalProgram,vs);
            GLES20.glAttachShader(externalProgram,fs);
            GLES20.glLinkProgram(externalProgram);
            int[] linked=new int[1];GLES20.glGetProgramiv(externalProgram,GLES20.GL_LINK_STATUS,linked,0);
            require(linked[0]!=0,"external GL link: "+GLES20.glGetProgramInfoLog(externalProgram));
        } finally {GLES20.glDeleteShader(vs);if(fs!=0)GLES20.glDeleteShader(fs);}
        externalPosition=GLES20.glGetAttribLocation(externalProgram,"aPosition");
        externalUv=GLES20.glGetAttribLocation(externalProgram,"aUv");
        externalSampler=GLES20.glGetUniformLocation(externalProgram,"uTexture");
        externalMatrix=GLES20.glGetUniformLocation(externalProgram,"uTexMatrix");
        require(externalPosition>=0 && externalUv>=0 && externalSampler>=0 && externalMatrix>=0,"external GL attributes");
        int[] names=new int[1];
        GLES20.glGenTextures(1,names,0);
        externalTextureId=names[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,externalTextureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
        checkGl("external setup");
    }

    /**
     * Pulls the newest decoded frame out of the BufferQueue. Called every sender-loop
     * iteration, even when the encoder is not due yet, so the decoder never backs up.
     */
    boolean pumpExternal() {
        if (externalTexture==null) return false;
        if (externalAvailable.get()<=externalPumped) return false;
        // Consume every queued frame, not just the oldest one. Otherwise a short
        // encoder stall leaves old frames in the BufferQueue and permanently adds
        // their latency to every later picture.
        do {
            externalTexture.updateTexImage();
            externalPumped++;
        } while (externalPumped<externalAvailable.get());
        externalFrame=true;
        return true;
    }

    boolean hasExternalFrame(){return externalFrame;}
    /** True once at least one decoded frame has been pulled into this texture. */
    boolean hasExternalFrameEver(){return externalTexture!=null && externalPumped>0;}
    /** Total BufferQueue frames consumed, used for the source-rate diagnostic. */
    long externalFrames(){return externalPumped;}

    /**
     * Draws the latest SurfaceTexture frame into the encoder input, optionally with a
     * full-size transparent battery-card overlay. The clip rect (top-left coordinates)
     * matches the CPU path's canvas clip so Scale.CROP does not paint display-area margins.
     * Returns whether the video frame was new.
     */
    boolean renderExternal(RectF dst,RectF clip,long ptsUs,Bitmap overlay,long overlaySerial) {
        if (externalTexture==null) return false;
        boolean fresh=externalFrame;
        GLES20.glViewport(0,0,width,height);
        GLES20.glClearColor(0f,0f,0f,1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if(clip!=null) {
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
            GLES20.glScissor(Math.round(clip.left),Math.round(height-clip.bottom),Math.round(clip.width()),Math.round(clip.height()));
        }
        GLES20.glUseProgram(externalProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,externalTextureId);
        externalTexture.getTransformMatrix(externalTransform);
        GLES20.glUniformMatrix4fv(externalMatrix,1,false,externalTransform,0);
        GLES20.glUniform1i(externalSampler,0);
        float left=-1f+2f*dst.left/width;
        float right=-1f+2f*dst.right/width;
        float top=1f-2f*dst.top/height;
        float bottom=1f-2f*dst.bottom/height;
        externalVertices.clear();
        externalVertices.put(new float[]{left,bottom,0,0, right,bottom,1,0, left,top,0,1, right,top,1,1}).position(0);
        GLES20.glVertexAttribPointer(externalPosition,2,GLES20.GL_FLOAT,false,16,externalVertices);
        GLES20.glEnableVertexAttribArray(externalPosition);
        externalVertices.position(2);
        GLES20.glVertexAttribPointer(externalUv,2,GLES20.GL_FLOAT,false,16,externalVertices);
        GLES20.glEnableVertexAttribArray(externalUv);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
        checkGl("external draw");
        if(overlay!=null) drawOverlay(overlay,overlaySerial);
        if(clip!=null) GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        require(EGLExt.eglPresentationTimeANDROID(display,window,ptsUs*1000),"eglPresentationTimeANDROID");
        require(EGL14.eglSwapBuffers(display,window),"eglSwapBuffers");
        externalFrame=false;
        return fresh;
    }

    private void drawOverlay(Bitmap overlay,long serial) {
        if(overlayTexture==0) {
            int[] names=new int[1];
            GLES20.glGenTextures(1,names,0);
            overlayTexture=names[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,overlayTexture);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
            overlayReady=false;
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,overlayTexture);
        if(!overlayReady || serial!=overlaySerial) {
            if(!overlayReady) {
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT,1);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,overlay,0);
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT,4);
                overlayReady=true;
            } else {
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT,1);
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D,0,0,0,overlay);
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT,4);
            }
            overlaySerial=serial;
        }
        GLES20.glUseProgram(program);
        GLES20.glUniform1i(sampler,1);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE,GLES20.GL_ONE_MINUS_SRC_ALPHA);
        vertices.position(0);
        GLES20.glVertexAttribPointer(position,2,GLES20.GL_FLOAT,false,16,vertices);
        GLES20.glEnableVertexAttribArray(position);
        vertices.position(2);
        GLES20.glVertexAttribPointer(uv,2,GLES20.GL_FLOAT,false,16,vertices);
        GLES20.glEnableVertexAttribArray(uv);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        checkGl("overlay draw");
    }

    void submit(Bitmap bitmap,long ptsUs,boolean changed) {
        GLES20.glViewport(0,0,width,height);GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,texture);
        if(!textureReady){GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,bitmap,0);textureReady=true;}
        else if(changed)GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D,0,0,0,bitmap);
        GLES20.glUniform1i(sampler,0);
        vertices.position(0);GLES20.glVertexAttribPointer(position,2,GLES20.GL_FLOAT,false,16,vertices);GLES20.glEnableVertexAttribArray(position);
        vertices.position(2);GLES20.glVertexAttribPointer(uv,2,GLES20.GL_FLOAT,false,16,vertices);GLES20.glEnableVertexAttribArray(uv);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);checkGl("draw");
        require(EGLExt.eglPresentationTimeANDROID(display,window,ptsUs*1000),"eglPresentationTimeANDROID");
        require(EGL14.eglSwapBuffers(display,window),"eglSwapBuffers");
    }
    private static int shader(int kind,String text) {
        int shader=GLES20.glCreateShader(kind);GLES20.glShaderSource(shader,text);GLES20.glCompileShader(shader);
        int[] compiled=new int[1];GLES20.glGetShaderiv(shader,GLES20.GL_COMPILE_STATUS,compiled,0);
        if(compiled[0]==0){String reason=GLES20.glGetShaderInfoLog(shader);GLES20.glDeleteShader(shader);throw new IllegalStateException("GL shader: "+reason);}
        return shader;
    }
    private static void require(boolean ok,String operation){if(!ok)throw new IllegalStateException(operation+" failed");}
    private static void checkGl(String operation){int error=GLES20.glGetError();if(error!=GLES20.GL_NO_ERROR)throw new IllegalStateException(operation+" GL=0x"+Integer.toHexString(error));}
    private void releaseExternal() {
        if(externalSurface!=null){externalSurface.release();externalSurface=null;}
        if(externalTexture!=null){externalTexture.release();externalTexture=null;}
        if(frameThread!=null){frameThread.quitSafely();frameThread=null;}
        externalPumped=0;externalFrame=false;externalBufferWidth=0;externalBufferHeight=0;
    }
    public void close() {
        releaseExternal();
        if(display!=EGL14.EGL_NO_DISPLAY){
            if(context!=EGL14.EGL_NO_CONTEXT && window!=EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display,window,window,context)){
                if(texture!=0)GLES20.glDeleteTextures(1,new int[]{texture},0);
                if(program!=0)GLES20.glDeleteProgram(program);
                if(externalTextureId!=0)GLES20.glDeleteTextures(1,new int[]{externalTextureId},0);
                if(externalProgram!=0)GLES20.glDeleteProgram(externalProgram);
                if(overlayTexture!=0)GLES20.glDeleteTextures(1,new int[]{overlayTexture},0);
            }
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT);
            if(window!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,window);
            if(context!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(display,context);
            EGL14.eglReleaseThread();EGL14.eglTerminate(display);
        }
        window=EGL14.EGL_NO_SURFACE;context=EGL14.EGL_NO_CONTEXT;display=EGL14.EGL_NO_DISPLAY;texture=0;program=0;textureReady=false;
        externalTextureId=0;externalProgram=0;externalPosition=externalUv=externalSampler=externalMatrix=-1;
        overlayTexture=0;overlayReady=false;overlaySerial=Long.MIN_VALUE;
        input.release();
    }
}
