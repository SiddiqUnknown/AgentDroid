use jni::objects::{JByteBuffer, JClass};
use jni::sys::{jboolean, jint, jlong, JNI_TRUE};
use jni::JNIEnv;

use crate::frame::{self, FrameError, FrameMetadata};

fn throw_frame_error(env: &mut JNIEnv, err: FrameError) {
    let class = match err {
        FrameError::NoActiveSession | FrameError::SessionStoppedOrStale => {
            "java/lang/IllegalStateException"
        }
        _ => "java/lang/IllegalArgumentException",
    };
    let _ = env.throw_new(class, err.to_string());
}

fn ingest_direct_buffer(
    env: &mut JNIEnv,
    buf: JByteBuffer,
    width: jint,
    height: jint,
    row_stride: jint,
    pixel_stride: jint,
    session_id: u64,
    expected_epoch: Option<u64>,
    meta: FrameMetadata,
) -> jlong {
    if width <= 0 || height <= 0 || row_stride <= 0 || pixel_stride <= 0 {
        throw_frame_error(
            env,
            FrameError::InvalidDimensions {
                width: width.max(0) as u32,
                height: height.max(0) as u32,
            },
        );
        return -1;
    }

    let ptr = match env.get_direct_buffer_address(&buf) {
        Ok(p) if !p.is_null() => p,
        _ => {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                "ByteBuffer must be a non-null direct ByteBuffer",
            );
            return -1;
        }
    };

    let cap = match env.get_direct_buffer_capacity(&buf) {
        Ok(c) if c > 0 => c,
        _ => {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                "Direct ByteBuffer has zero or invalid capacity",
            );
            return -1;
        }
    };

    // SAFETY: `ptr` and `cap` come directly from JNI GetDirectBufferAddress /
    // GetDirectBufferCapacity on the live `buf` object passed to this synchronous JNI call.
    // Kotlin holds ScreenCapture's capture lock across acquireLatestImage -> JNI -> image.close().
    // The slice is strictly borrowed for the duration of `ingest_rgba_for_session_epoch` and never
    // retained or stored beyond this call.
    let rgba_slice: &[u8] = unsafe { std::slice::from_raw_parts(ptr as *const u8, cap) };

    match frame::ingest_rgba_for_session_epoch(
        session_id,
        expected_epoch,
        rgba_slice,
        width as u32,
        height as u32,
        row_stride as u32,
        pixel_stride as u32,
        meta,
    ) {
        Ok(frame_id) => frame_id as jlong,
        Err(FrameError::SessionStoppedOrStale) | Err(FrameError::StaleOrDuplicateFrame) => {
            // Normal race during stop/teardown or stale/duplicate timestamp: return -1 cleanly.
            -1
        }
        Err(err) => {
            throw_frame_error(env, err);
            -1
        }
    }
}

/// JNI entrypoint for `dev.agentdroid.NativeFrame.ingest(ByteBuffer, Int, Int, Int, Int)`
/// bound to the active session ID.
#[no_mangle]
pub extern "system" fn Java_dev_agentdroid_NativeFrame_ingest<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    direct_buffer: JByteBuffer<'local>,
    width: jint,
    height: jint,
    row_stride: jint,
    pixel_stride: jint,
) -> jlong {
    let sid = frame::active_session_id();
    let epoch = frame::active_session_epoch(sid);
    let meta = FrameMetadata::fullscreen(width.max(0) as u32, height.max(0) as u32);
    ingest_direct_buffer(
        &mut env,
        direct_buffer,
        width,
        height,
        row_stride,
        pixel_stride,
        sid,
        epoch,
        meta,
    )
}

/// JNI entrypoint for `dev.agentdroid.NativeFrame.ingestForSession(...)` with explicit
/// session & epoch binding, producer frame generation & timestamp, display dimensions,
/// rotation, visibility, and content bounds.
#[no_mangle]
pub extern "system" fn Java_dev_agentdroid_NativeFrame_ingestForSession<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    direct_buffer: JByteBuffer<'local>,
    width: jint,
    height: jint,
    row_stride: jint,
    pixel_stride: jint,
    session_id: jlong,
    session_epoch: jlong,
    display_id: jint,
    rotation_degrees: jint,
    display_width: jint,
    display_height: jint,
    content_left: jint,
    content_top: jint,
    content_width: jint,
    content_height: jint,
    content_visible: jboolean,
    geometry_verified: jboolean,
    frame_generation: jlong,
    frame_timestamp_ns: jlong,
) -> jlong {
    if session_id <= 0 || session_epoch <= 0 || frame_generation <= 0 || frame_timestamp_ns <= 0 {
        return -1;
    }
    let meta = FrameMetadata {
        rotation_degrees,
        display_width: display_width.max(0) as u32,
        display_height: display_height.max(0) as u32,
        content_left,
        content_top,
        content_width: content_width.max(0) as u32,
        content_height: content_height.max(0) as u32,
        content_visible: content_visible == JNI_TRUE,
        geometry_verified: geometry_verified == JNI_TRUE,
        display_id,
        frame_generation: frame_generation as u64,
        frame_timestamp_ns,
    };
    ingest_direct_buffer(
        &mut env,
        direct_buffer,
        width,
        height,
        row_stride,
        pixel_stride,
        session_id as u64,
        Some(session_epoch as u64),
        meta,
    )
}
