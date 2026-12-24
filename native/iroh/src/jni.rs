//! JNI entry points of `com.thoxy.teluma.feature.link.iroh.IrohJni` (static natives) and the events thread,
//! which calls `Iroh.onNative(kind, peer, data, a, b, text)` on the Kotlin object given to `start`.
//!
//! A handle is a `Box<Handle>` turned into a `long`; `close` takes it back. Every call but `close` returns
//! at once. Kinds (keep in step with `Iroh.kt`):
//! 0 READY (peer = id, text = addr), 1 MESSAGE (peer, data, a = reliable), 2 PEER_UP (peer, a = outgoing),
//! 3 PEER_DOWN (peer, text = reason), 4 PATH (peer, a = rtt ms, b = direct, text = addr),
//! 5 RELAY (a = connected, text = url), 6 SEND_FAILED (peer, text), 7 TOPIC (peer = from, data, text = topic),
//! 8 NEIGHBOR (peer, a = up, text = topic), 9 ADDR (text), 10 ERROR (text).

use jni::{
    errors::{LogErrorAndDefault, ThrowRuntimeExAndDefault},
    jni_sig, jni_str,
    objects::{JByteArray, JClass, JObject, JString},
    sys::{jboolean, jint, jlong},
    Env, EnvUnowned, JValue,
};

use crate::{
    handle::Handle,
    node::{self, Event, Options},
};

/// Errors of these calls: JNI's, or ours (a message), thrown to Kotlin as a RuntimeException or logged.
#[derive(Debug)]
struct Error(String);

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Error {}

impl From<jni::errors::Error> for Error {
    fn from(e: jni::errors::Error) -> Self {
        Error(e.to_string())
    }
}

fn handle<'a>(h: jlong) -> Option<&'a Handle> {
    // Safety: the long is a Box<Handle> from `start` until `close` takes it back; Kotlin never uses it after
    if h == 0 {
        None
    } else {
        Some(unsafe { &*(h as *const Handle) })
    }
}

fn string(env: &Env, s: &JString) -> Result<String, Error> {
    if s.is_null() {
        Ok(String::new())
    } else {
        Ok(s.try_to_string(env)?)
    }
}

fn bytes32(env: &Env, a: &JByteArray) -> Result<Option<[u8; 32]>, Error> {
    if a.is_null() {
        return Ok(None);
    }
    Ok(env.convert_byte_array(a)?.try_into().ok())
}

fn jbool(b: jboolean) -> bool {
    #[allow(clippy::unnecessary_cast)]
    let v = b as u8;
    v != 0
}

fn to_jbool(b: bool) -> jboolean {
    if b {
        jni::sys::JNI_TRUE
    } else {
        jni::sys::JNI_FALSE
    }
}

/// Once per process: gives iroh the JavaVM and the application context (it reads the DNS servers through
/// ConnectivityManager), and sets the log filter.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_init<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    context: JObject<'l>,
    log_filter: JString<'l>,
) {
    static ONCE: std::sync::Once = std::sync::Once::new();
    env.with_env(|env| -> Result<(), Error> {
        let filter = string(env, &log_filter)?;
        crate::log::init(if filter.is_empty() { "warn" } else { &filter });
        let mut result = Ok(());
        ONCE.call_once(|| {
            result = (|| {
                let vm = env.get_java_vm()?;
                let ctx = env.new_global_ref(&context)?;
                let raw = ctx.as_obj().as_raw();
                // the context lives as long as the process
                std::mem::forget(ctx);
                // Safety: a valid JavaVM and a global reference that is never deleted
                #[cfg(target_os = "android")]
                unsafe {
                    iroh::dns::install_android_jni_context(vm.get_raw().cast(), raw.cast())
                };
                #[cfg(not(target_os = "android"))]
                let _ = (vm, raw);
                Ok(())
            })();
        });
        result
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// The endpoint id of a secret (64 hex characters).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_idOf<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    secret: JByteArray<'l>,
) -> JString<'l> {
    env.with_env(|env| -> Result<JString<'l>, Error> {
        let s = bytes32(env, &secret)?.ok_or_else(|| Error("a 32-byte secret is needed".into()))?;
        Ok(env.new_string(node::id_of(&s))?)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Starts a node; returns its handle (throws when the runtime or the events thread cannot start).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_start<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    secret: JByteArray<'l>,
    flags: jint,
    relays: JString<'l>,
    listener: JObject<'l>,
) -> jlong {
    env.with_env(|env| -> Result<jlong, Error> {
        let s = bytes32(env, &secret)?.ok_or_else(|| Error("a 32-byte secret is needed".into()))?;
        let relays: Vec<String> = string(env, &relays)?.split_whitespace().map(str::to_string).collect();
        let listener = env.new_global_ref(&listener)?;
        let vm = env.get_java_vm()?;
        let h = Handle::start(Options::from_flags(s, flags, relays), move |events| {
            // attached once for its whole life, under its own name (else the VM calls it Thread-N)
            let config = || jni::vm::AttachConfig::new().thread_name(jni::jni_str!("iroh-events"));
            let _ = vm.attach_current_thread_with_config(config, Some(16), |env| -> Result<(), jni::errors::Error> {
                while let Some(e) = events.next() {
                    let r = env.with_local_frame(8, |env| deliver(env, listener.as_obj(), e));
                    if r.is_err() && env.exception_check() {
                        env.exception_describe();
                        env.exception_clear();
                    }
                }
                Ok(())
            });
            // the listener's global reference is let go here, on this (attached) thread
        })
        .map_err(Error)?;
        Ok(Box::into_raw(Box::new(h)) as jlong)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

fn deliver(env: &mut Env, listener: &JObject, e: Event) -> Result<(), Error> {
    let (kind, peer, data, a, b, text): (i32, Option<String>, Option<Vec<u8>>, i64, i64, Option<String>) = match e {
        Event::Ready { id, addr } => (0, Some(id), None, 0, 0, Some(addr)),
        Event::Message { peer, data, reliable } => (1, Some(peer), Some(data), reliable as i64, 0, None),
        Event::PeerUp { peer, outgoing } => (2, Some(peer), None, outgoing as i64, 0, None),
        Event::PeerDown { peer, reason } => (3, Some(peer), None, 0, 0, Some(reason)),
        Event::Path { peer, direct, rtt_ms, addr } => (4, Some(peer), None, rtt_ms as i64, direct as i64, Some(addr)),
        Event::Relay { connected, url } => (5, None, None, connected as i64, 0, Some(url)),
        Event::SendFailed { peer, reason } => (6, Some(peer), None, 0, 0, Some(reason)),
        Event::Topic { topic, from, data } => (7, Some(from), Some(data), 0, 0, Some(topic)),
        Event::Neighbor { topic, peer, up } => (8, Some(peer), None, up as i64, 0, Some(topic)),
        Event::Addr { addr } => (9, None, None, 0, 0, Some(addr)),
        Event::Error { what } => (10, None, None, 0, 0, Some(what)),
        Event::Sent { peer, token, ok } => (11, Some(peer), None, token as i64, ok as i64, None),
    };
    let peer = match peer {
        Some(p) => JObject::from(env.new_string(p)?),
        None => JObject::null(),
    };
    let data = match data {
        Some(d) => JObject::from(env.byte_array_from_slice(&d)?),
        None => JObject::null(),
    };
    let text = match text {
        Some(t) => JObject::from(env.new_string(t)?),
        None => JObject::null(),
    };
    env.call_method(
        listener,
        jni_str!("onNative"),
        jni_sig!("(ILjava/lang/String;[BJJLjava/lang/String;)V"),
        &[JValue::Int(kind), JValue::Object(&peer), JValue::Object(&data), JValue::Long(a), JValue::Long(b), JValue::Object(&text)],
    )?;
    Ok(())
}

/// This endpoint's address (`<id> relay:<url> <ip:port>...`), null before it is bound.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_addr<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
) -> JString<'l> {
    env.with_env(|env| -> Result<JString<'l>, Error> {
        match handle(h).and_then(|h| h.addr()) {
            Some(a) => Ok(env.new_string(a)?),
            None => Ok(JString::default()),
        }
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_send<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
    peer: JString<'l>,
    data: JByteArray<'l>,
    reliable: jboolean,
    token: jlong,
) -> jboolean {
    env.with_env(|env| -> Result<jboolean, Error> {
        let Some(h) = handle(h) else { return Ok(to_jbool(false)) };
        let p = string(env, &peer)?;
        let d = env.convert_byte_array(&data)?;
        Ok(to_jbool(h.send_tracked(&p, d, jbool(reliable), token as u64)))
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_connect<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
    addr: JString<'l>,
) -> jboolean {
    env.with_env(|env| -> Result<jboolean, Error> {
        let Some(h) = handle(h) else { return Ok(to_jbool(false)) };
        Ok(to_jbool(h.connect(&string(env, &addr)?)))
    })
    .resolve::<LogErrorAndDefault>()
}

/// Remembers a peer's addresses (`<id> relay:<url> <ip:port>...`) without dialing it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_addAddr<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
    addr: JString<'l>,
) -> jboolean {
    env.with_env(|env| -> Result<jboolean, Error> {
        let Some(h) = handle(h) else { return Ok(to_jbool(false)) };
        Ok(to_jbool(h.add_addr(&string(env, &addr)?)))
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_disconnect<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
    peer: JString<'l>,
) -> jboolean {
    env.with_env(|env| -> Result<jboolean, Error> {
        let Some(h) = handle(h) else { return Ok(to_jbool(false)) };
        Ok(to_jbool(h.disconnect(&string(env, &peer)?)))
    })
    .resolve::<LogErrorAndDefault>()
}

/// The link to a peer as JSON (paths, round trips, packets sent and lost), null without a link.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_peerInfo<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
    peer: JString<'l>,
) -> JString<'l> {
    env.with_env(|env| -> Result<JString<'l>, Error> {
        let p = string(env, &peer)?;
        match handle(h).and_then(|h| h.peer_info(&p)) {
            Some(s) => Ok(env.new_string(s)?),
            None => Ok(JString::default()),
        }
    })
    .resolve::<LogErrorAndDefault>()
}

/// Peers with a link up, one per line.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_peers<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
) -> JString<'l> {
    env.with_env(|env| -> Result<JString<'l>, Error> {
        Ok(env.new_string(handle(h).map(|h| h.peers().join("\n")).unwrap_or_default())?)
    })
    .resolve::<LogErrorAndDefault>()
}

/// Joins a gossip topic (32 bytes), starting from the peers given (ids, whitespace separated).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_joinTopic<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
    topic: JByteArray<'l>,
    bootstrap: JString<'l>,
) -> jboolean {
    env.with_env(|env| -> Result<jboolean, Error> {
        let (Some(h), Some(t)) = (handle(h), bytes32(env, &topic)?) else { return Ok(to_jbool(false)) };
        let b: Vec<String> = string(env, &bootstrap)?.split_whitespace().map(str::to_string).collect();
        Ok(to_jbool(h.join_topic(t, &b)))
    })
    .resolve::<LogErrorAndDefault>()
}

/// Joins the room of a secret; returns the room's topic (32 bytes), null when closed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_joinRoom<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
    secret: JByteArray<'l>,
) -> JByteArray<'l> {
    env.with_env(|env| -> Result<JByteArray<'l>, Error> {
        let Some(h) = handle(h) else { return Ok(JByteArray::default()) };
        let s = env.convert_byte_array(&secret)?;
        match h.join_room(&s) {
            Some(t) => Ok(env.byte_array_from_slice(&t)?),
            None => Ok(JByteArray::default()),
        }
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_broadcast<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
    topic: JByteArray<'l>,
    data: JByteArray<'l>,
) -> jboolean {
    env.with_env(|env| -> Result<jboolean, Error> {
        let (Some(h), Some(t)) = (handle(h), bytes32(env, &topic)?) else { return Ok(to_jbool(false)) };
        let d = env.convert_byte_array(&data)?;
        Ok(to_jbool(h.broadcast(t, d)))
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_leave<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
    topic: JByteArray<'l>,
) -> jboolean {
    env.with_env(|env| -> Result<jboolean, Error> {
        let (Some(h), Some(t)) = (handle(h), bytes32(env, &topic)?) else { return Ok(to_jbool(false)) };
        Ok(to_jbool(h.leave(t)))
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_networkChange<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
) -> jboolean {
    env.with_env(|_env| -> Result<jboolean, Error> { Ok(to_jbool(handle(h).is_some_and(|h| h.network_change()))) })
        .resolve::<LogErrorAndDefault>()
}

/// Closes the node and frees the handle; blocks up to about 6 s (call it off the main thread).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_thoxy_teluma_feature_link_iroh_IrohJni_close<'l>(
    mut env: EnvUnowned<'l>,
    _class: JClass<'l>,
    h: jlong,
) {
    env.with_env(|_env| -> Result<(), Error> {
        if h != 0 {
            // Safety: the Box made by `start`, taken back once (Kotlin zeroes its copy first)
            let h = unsafe { Box::from_raw(h as *mut Handle) };
            h.close();
        }
        Ok(())
    })
    .resolve::<LogErrorAndDefault>()
}
