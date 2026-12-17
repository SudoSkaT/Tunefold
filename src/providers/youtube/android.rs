//! JNI adapter for the opt-in Android YouTube catalog and stream resolver.
//!
//! This module is compiled only by `android-youtube`. It composes the same
//! provider-neutral catalog/stream registries used by desktop; Android UI and
//! the audio engine only exchange serialized domain tracks and remote sources.

use std::future::Future;
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::{Arc, OnceLock};

use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use serde_json::{json, Value};
use tokio::runtime::Runtime;

use crate::api::ComposedMedia;
use crate::catalog::CatalogError;
use crate::domain::album::Album;
use crate::domain::artist::Artist;
use crate::domain::external_playlist::ExternalPlaylist;
use crate::domain::lyrics::SyncLyrics;
use crate::domain::source::Source;
use crate::domain::track::Track;
use crate::infrastructure::config::FeatureFlags;

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static MEDIA: OnceLock<ComposedMedia> = OnceLock::new();
static JAVA_VM: OnceLock<JavaVM> = OnceLock::new();
static PO_TOKEN_BRIDGE: OnceLock<GlobalRef> = OnceLock::new();

struct AndroidPoTokenProvider;

impl rustypipe::client::PoTokenProvider for AndroidPoTokenProvider {
    fn mint_tokens<'a>(
        &'a self,
        idents: &'a [&'a str],
    ) -> Pin<Box<dyn Future<Output = Result<Vec<String>, String>> + Send + 'a>> {
        let idents: Vec<String> = idents.iter().map(|ident| (*ident).to_owned()).collect();
        Box::pin(async move {
            tokio::task::spawn_blocking(move || {
                let refs: Vec<&str> = idents.iter().map(String::as_str).collect();
                mint_po_tokens(&refs)
            })
            .await
            .map_err(|error| format!("PO token bridge task failed: {error}"))?
        })
    }
}

pub(super) fn po_token_provider() -> Arc<dyn rustypipe::client::PoTokenProvider> {
    Arc::new(AndroidPoTokenProvider)
}

fn clear_pending_exception(env: &mut JNIEnv<'_>) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
}

fn mint_po_tokens(idents: &[&str]) -> Result<Vec<String>, String> {
    let vm = JAVA_VM
        .get()
        .ok_or_else(|| "JavaVM is not initialized".to_string())?;
    let bridge = PO_TOKEN_BRIDGE
        .get()
        .ok_or_else(|| "PO token bridge is not initialized".to_string())?;
    let mut env = vm
        .attach_current_thread()
        .map_err(|error| error.to_string())?;
    let array = env
        .new_object_array(idents.len() as i32, "java/lang/String", JObject::null())
        .map_err(|error| error.to_string())?;
    for (index, ident) in idents.iter().enumerate() {
        let value = env.new_string(ident).map_err(|error| error.to_string())?;
        env.set_object_array_element(&array, index as i32, value)
            .map_err(|error| error.to_string())?;
    }
    let result = match env.call_static_method(
        bridge,
        "mintTokens",
        "([Ljava/lang/String;)Ljava/lang/String;",
        &[JValue::Object(&array)],
    ) {
        Ok(result) => result,
        Err(error) => {
            clear_pending_exception(&mut env);
            return Err(error.to_string());
        }
    };
    let object = result.l().map_err(|error| error.to_string())?;
    if object.is_null() {
        return Err("Android PO token provider failed".to_string());
    }
    let java_string = JString::from(object);
    let string = env
        .get_string(&java_string)
        .map_err(|error| error.to_string())?;
    let output: String = string.into();
    let tokens: Vec<String> = output.split_whitespace().map(str::to_owned).collect();
    if tokens.len() != idents.len() {
        return Err(format!(
            "Android PO token provider returned {} tokens for {} identifiers",
            tokens.len(),
            idents.len()
        ));
    }
    Ok(tokens)
}

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("tunefold-youtube")
            .build()
            .expect("Android provider runtime initialization")
    })
}

fn read_string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Result<String, String> {
    env.get_string(value)
        .map(|s| s.to_string_lossy().into_owned())
        .map_err(|error| error.to_string())
}

fn return_json(env: &mut JNIEnv<'_>, value: Value) -> jstring {
    let text = value.to_string();
    env.new_string(text)
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn failure(category: &str, message: impl Into<String>) -> Value {
    json!({"ok": false, "category": category, "error": message.into()})
}

fn encode_tracks(tracks: Vec<Track>) -> Value {
    json!({"ok": true, "tracks": tracks})
}

fn encode_albums(albums: Vec<Album>) -> Value {
    json!({"ok": true, "albums": albums})
}

fn encode_artists(artists: Vec<Artist>) -> Value {
    json!({"ok": true, "artists": artists})
}

fn encode_playlists(playlists: Vec<ExternalPlaylist>) -> Value {
    json!({"ok": true, "playlists": playlists})
}

fn catalog_error_category(error: &CatalogError) -> &'static str {
    match error {
        CatalogError::Http(_) => "network_error",
        CatalogError::Api { status: 429, .. } => "provider_unavailable",
        CatalogError::Api { .. } => "metadata_unavailable",
        CatalogError::NotFound { .. } => "metadata_unavailable",
        CatalogError::Invalid { .. } => "metadata_unavailable",
        CatalogError::Config(_) => "provider_unavailable",
        CatalogError::Other(_) => "metadata_unavailable",
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_initializeYoutube(
    mut env: JNIEnv,
    _class: JClass,
    cache_dir: JString,
) -> jboolean {
    let path = match read_string(&mut env, &cache_dir) {
        Ok(path) if !path.trim().is_empty() => PathBuf::from(path),
        _ => return JNI_FALSE,
    };
    if let Ok(vm) = env.get_java_vm() {
        let _ = JAVA_VM.set(vm);
    }
    if PO_TOKEN_BRIDGE.get().is_none() {
        match env.find_class("com/tunefold/app/PoTokenBridge") {
            Ok(class) => match env.new_global_ref(&class) {
                Ok(class) => {
                    let _ = PO_TOKEN_BRIDGE.set(class);
                }
                Err(_) => {
                    clear_pending_exception(&mut env);
                    return JNI_FALSE;
                }
            },
            Err(_) => {
                clear_pending_exception(&mut env);
                return JNI_FALSE;
            }
        }
    }
    let _ = runtime();
    if MEDIA.get().is_none() {
        let flags = FeatureFlags {
            youtube_provider: true,
            ..FeatureFlags::default()
        };
        let _ = MEDIA.set(crate::api::compose_media_in_memory(&flags, Some(path)));
    }
    // Touch the runtime here so an initialization error is returned before UI
    // commands begin. Provider construction itself does no network request.
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_searchYoutube(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
    limit: jint,
) -> jstring {
    let query = match read_string(&mut env, &query) {
        Ok(query) if !query.trim().is_empty() => query,
        _ => return return_json(&mut env, failure("search_failed", "Search query is empty")),
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .search_tracks(&query, limit.clamp(1, 25) as u32)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok(tracks) => return_json(&mut env, encode_tracks(tracks)),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_searchAlbumsYoutube(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
    limit: jint,
) -> jstring {
    let query = match read_string(&mut env, &query) {
        Ok(query) if !query.trim().is_empty() => query,
        _ => return return_json(&mut env, failure("search_failed", "Search query is empty")),
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .search_albums(&query, limit.clamp(1, 25) as u32)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok(albums) => return_json(&mut env, encode_albums(albums)),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_searchArtistsYoutube(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
    limit: jint,
) -> jstring {
    let query = match read_string(&mut env, &query) {
        Ok(query) if !query.trim().is_empty() => query,
        _ => return return_json(&mut env, failure("search_failed", "Search query is empty")),
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .search_artists(&query, limit.clamp(1, 25) as u32)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok(artists) => return_json(&mut env, encode_artists(artists)),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_searchPlaylistsYoutube(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
    limit: jint,
) -> jstring {
    let query = match read_string(&mut env, &query) {
        Ok(query) if !query.trim().is_empty() => query,
        _ => return return_json(&mut env, failure("search_failed", "Search query is empty")),
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .search_playlists(&query, limit.clamp(1, 25) as u32)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok(playlists) => return_json(&mut env, encode_playlists(playlists)),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_artistContentYoutube(
    mut env: JNIEnv,
    _class: JClass,
    artist_id: JString,
) -> jstring {
    let artist_id = match read_string(&mut env, &artist_id) {
        Ok(id) if !id.trim().is_empty() => id,
        _ => return return_json(&mut env, failure("invalid_request", "artist id is empty")),
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .artist_content(&artist_id)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok((artist, tracks, albums)) => {
            let value = json!({
                "ok": true,
                "artist": artist,
                "tracks": tracks,
                "albums": albums,
            });
            return_json(&mut env, value)
        }
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

/// Tracks related to a video, for Home and autoplay.
///
/// Uses the provider's own `related` list; the Android layer applies its own
/// deduplication (current track, queue, liked and recently played).
#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_relatedYoutube(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
    _limit: jint,
) -> jstring {
    // The limit is accepted for symmetry with the other JNI entry points, but the
    // Android layer owns selection and dedup, so the provider returns its own
    // list untouched.
    let video_id = match read_string(&mut env, &video_id) {
        Ok(id) if !id.trim().is_empty() => id,
        _ => return return_json(&mut env, failure("invalid_request", "video id is empty")),
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .related(&video_id)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok(tracks) => return_json(&mut env, encode_tracks(tracks)),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_resolveYoutubeUrl(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jstring {
    let url = match read_string(&mut env, &url) {
        Ok(url) => url,
        Err(error) => return return_json(&mut env, failure("invalid_url", error)),
    };
    let video_id = match super::link::parse_link(&url) {
        super::link::LinkKind::VideoId(id) => id,
        super::link::LinkKind::PlaylistId(_) => {
            return return_json(
                &mut env,
                failure(
                    "unsupported_media",
                    "Playlist links are not playable tracks",
                ),
            )
        }
        super::link::LinkKind::Invalid => {
            return return_json(&mut env, failure("invalid_url", "Unsupported YouTube URL"))
        }
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .get_track(&video_id)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok(track) => return_json(&mut env, encode_tracks(vec![track])),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

/// Synchronised lyrics for a track the caller only knows by its own words.
///
/// Goes through LRCLIB directly, which is the point: the karaoke source is not a
/// streaming provider and must keep working in binaries that compile none. The LRC
/// is parsed by the same [`SyncLyrics`] the console uses, and returned as timed
/// lines so the caller can pick the active one per position without asking again.
///
/// Returns `{"ok": false}` when there is no synchronised lyric: a plain lyric is
/// never mixed in as an alternative, because a line that is not timed is a line
/// that cannot be the line being sung.
#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_syncedLyrics(
    mut env: JNIEnv,
    _class: JClass,
    title: JString,
    artist: JString,
    duration_ms: jint,
) -> jstring {
    let title = match read_string(&mut env, &title) {
        Ok(value) => value,
        Err(error) => return return_json(&mut env, failure("invalid_request", error)),
    };
    let artist = match read_string(&mut env, &artist) {
        Ok(value) => value,
        Err(error) => return return_json(&mut env, failure("invalid_request", error)),
    };
    let result = (|| {
        let mut track = Track::new(
            title.trim().to_string(),
            vec![Artist::new(artist.trim().to_string(), None, None, None)],
            Source::YouTube,
        );
        if duration_ms > 0 {
            track.duration = Some(std::time::Duration::from_millis(duration_ms as u64));
        }
        let client = crate::providers::lyrics::lrclib_client();
        let lrc = runtime()
            .block_on(crate::providers::lyrics::fetch_lrclib_lyrics(
                &client, &track,
            ))
            .ok_or_else(|| {
                (
                    "lyrics_unavailable",
                    "No synchronised lyrics were found".to_string(),
                )
            })?;
        let parsed = SyncLyrics::parse(&lrc);
        if parsed.is_empty() {
            return Err((
                "lyrics_unavailable",
                "The lyric has no timed line".to_string(),
            ));
        }
        let lines: Vec<Value> = parsed
            .lines
            .iter()
            .map(|line| {
                json!({
                    "t": line.time.as_millis() as i64,
                    "s": line.text,
                })
            })
            .collect();
        Ok(json!({"ok": true, "lines": lines}))
    })();
    match result {
        Ok(value) => return_json(&mut env, value),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

/// Metadata and entries for an external YouTube playlist.
#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_playlistYoutube(
    mut env: JNIEnv,
    _class: JClass,
    playlist_id: JString,
) -> jstring {
    let playlist_id = match read_string(&mut env, &playlist_id) {
        Ok(id) if !id.trim().is_empty() => id,
        _ => return return_json(&mut env, failure("invalid_request", "playlist id is empty")),
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .playlist(&playlist_id)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok(playlist) => return_json(&mut env, json!({"ok": true, "playlist": playlist})),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

/// Metadata for a video the caller only holds an identity for.
///
/// `resolveYoutubeUrl` needs a link to parse; a remembered track has only the
/// provider's own id for it, and that is all `get_track` asks for. This is the
/// missing half for anything saved before its metadata was kept: L1K3D holds
/// identities, `Descargadas` holds files, and neither holds a cover.
///
/// The id is the provider's, so this stays inside this module: nothing outside
/// `providers/youtube` learns what a YouTube identity looks like.
#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_metadataYoutube(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
) -> jstring {
    let video_id = match read_string(&mut env, &video_id) {
        Ok(id) if !id.trim().is_empty() => id,
        _ => return return_json(&mut env, failure("invalid_request", "video id is empty")),
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .get_track(&video_id)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok(track) => return_json(&mut env, encode_tracks(vec![track])),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_albumTracksYoutube(
    mut env: JNIEnv,
    _class: JClass,
    album_id: JString,
) -> jstring {
    let album_id = match read_string(&mut env, &album_id) {
        Ok(id) if !id.trim().is_empty() => id,
        _ => return return_json(&mut env, failure("invalid_request", "album id is empty")),
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let provider = media.catalog.get(Source::YouTube).ok_or_else(|| {
            (
                "provider_unavailable",
                "YouTube catalog is disabled".to_string(),
            )
        })?;
        runtime().block_on(async {
            provider
                .get_album_tracks(&album_id)
                .await
                .map_err(|error| (catalog_error_category(&error), error.to_string()))
        })
    })();
    match result {
        Ok(tracks) => return_json(&mut env, encode_tracks(tracks)),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tunefold_app_TunefoldBridge_resolveYoutubeSource(
    mut env: JNIEnv,
    _class: JClass,
    track_json: JString,
) -> jstring {
    let raw = match read_string(&mut env, &track_json) {
        Ok(raw) => raw,
        Err(error) => return return_json(&mut env, failure("source_resolution_failed", error)),
    };
    let track: Track = match serde_json::from_str::<Track>(&raw) {
        Ok(track) if track.source == Source::YouTube && track.external_id.is_some() => track,
        _ => {
            return return_json(
                &mut env,
                failure("invalid_url", "Track has no valid YouTube identity"),
            )
        }
    };
    let result = (|| {
        let media = MEDIA.get().ok_or_else(|| {
            (
                "provider_unavailable",
                "provider is not initialized".to_string(),
            )
        })?;
        let before = media.stream_resolver.cache_stats();
        let source = runtime().block_on(async {
            media
                .stream_resolver
                .resolve(&track)
                .await
                .map_err(|error| {
                    let category = match error.root.category {
                        crate::media::FailureCategory::Unsupported => "unsupported_media",
                        crate::media::FailureCategory::NetworkFailure => "network_error",
                        crate::media::FailureCategory::AuthenticationRequired => {
                            "authentication_required"
                        }
                        crate::media::FailureCategory::ProviderUnavailable => {
                            "provider_unavailable"
                        }
                        crate::media::FailureCategory::Timeout => "network_error",
                        _ => "source_resolution_failed",
                    };
                    (category, error.to_string())
                })
        })?;
        let after = media.stream_resolver.cache_stats();
        Ok((source, after.0 > before.0, after.1 > before.1))
    })();
    match result {
        Ok((source, cache_hit, cache_miss)) => return_json(
            &mut env,
            json!({
                "ok": true,
                "source": source,
                "source_cache": if cache_hit { "hit" } else if cache_miss { "miss" } else { "none" }
            }),
        ),
        Err((category, message)) => return_json(&mut env, failure(category, message)),
    }
}
