package com.gld.rtsp_camera

import android.media.MediaFormat

class H265Encoder(
    width: Int, height: Int, bitrate: Int, framerate: Int, gop: Int, frameProvider: H264FrameProvider
) : SurfaceVideoEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height, bitrate, framerate, gop, frameProvider)
