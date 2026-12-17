//! Cliente de YouTube / YouTube Music (rustypipe) — núcleo del adaptador.
//!
//! Responsabilidades (capa PROVIDER, nunca importada fuera de `providers/`):
//! - metadata vía search/details/artist/album/related;
//! - letras sincronizadas vía LRCLIB (ver [`super::lyrics`]);
//! - resolución de stream de audio con clientes directos Android/iOS + PO
//!   tokens, verificación por rangos y cachés (memoria + dedupe en vuelo);
//! - mapeo a modelos de dominio vía [`super::mapper`].
//!
//! Los errores de la ruta de streaming salen tipados como [`ResolveFail`]
//! para que el adaptador los traduzca a la taxonomía estructural.
//!
use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, Instant};

use async_trait::async_trait;
use rustypipe::client::{ClientType, RustyPipe};
use rustypipe::model::{MusicAlbum, MusicArtist};

use super::mapper::{best_thumbnail, map_track, THUMB_FALLBACK};
use super::metadata_cache::MetadataCache;
use crate::catalog::{CatalogError as ProviderError, CatalogProvider};
use crate::domain::external_playlist::ExternalPlaylist;
use crate::domain::source::Source;
use crate::domain::track::Thumbnail;
use crate::domain::{album::Album, artist::Artist, track::Track};
use crate::media::FailureCategory;
use crate::providers::lyrics::fetch_lrclib_lyrics;

/// Directorio donde rustypipe guarda su caché (`rustypipe_cache.json`,
/// `bg_snapshot.bin` y reportes): `~/.cache/tunefold/rustypipe` (XDG).
fn cache_dir() -> std::path::PathBuf {
    crate::infrastructure::dirs::cache_dir().join("rustypipe")
}

/// Número máximo de intentos de resolución de stream. Cada intento fuerza un
/// visitor_data nuevo (YouTube marca como bloqueado el del pool cacheado y sus
/// streams responden 403 al descargar).
const RESOLVE_ATTEMPTS: usize = 2;
/// Pausa entre intentos de resolución: da margen a que YouTube "desbloquee" y
/// evita disparar el anti-bot con peticiones encadenadas.
const RESOLVE_BACKOFF: Duration = Duration::from_secs(1);

/// TTL de la caché en memoria de streams resueltos. Las URLs de googlevideo
/// viven horas, así que reutilizar la resolución de un video ya pedido (replay,
/// retry tras un 403 puntual) evita toda la ronda de visitor/player/verificación.
pub const STREAM_CACHE_TTL: Duration = Duration::from_secs(20 * 60);
/// Timeout de la verificación de un candidato (GET plano de cabeceras). Un
/// stream muerto responde lento o nunca: acotar aquí convierte el peor caso de
/// una verificación en segundos en vez de los 15s del cliente general.
const VERIFY_TIMEOUT: Duration = Duration::from_secs(4);
/// Cuántos candidatos se verifican a la vez en paralelo.
const VERIFY_CONCURRENCY: usize = 4;
/// Tiempo máximo de espera cuando otro hilo ya está resolviendo el mismo video.
const INFLIGHT_TIMEOUT: Duration = Duration::from_secs(12);
/// Periodo de sondeo de un resolución concurrente en curso.
const INFLIGHT_POLL: Duration = Duration::from_millis(50);

/// Cabeceras de contexto para descargar streams de googlevideo. El CDN no
/// valida el contexto en los GET por rangos (los probes `probe_boundary`
/// sirven 206 sin ninguna cabecera); se adjuntan por higiene, coherentes con
/// el cliente primario (VISIONOS).
const STREAM_HEADERS: &[(&str, &str)] = &[
    ("User-Agent", rustypipe::client::VISIONOS_UA),
    ("Referer", "https://www.youtube.com/"),
    ("Origin", "https://www.youtube.com"),
];

/// Primer byte que puede quedar detrás del techo posicional que YouTube aplica
/// a las URLs resueltas con clientes capados (ANDROID_VR/iOS): ~1 MiB. Un
/// stream sano sirve cualquier byte del archivo; uno capado responde 403 a
/// partir de esta frontera (ver `probe_clients`).
const CAP_FLOOR: u64 = 1024 * 1024;
/// Inicio del sondeo de prefijo: valida que el primer MiB servible responde.
const PREFIX_PROBE_START: u64 = 512 * 1024;
/// Sonda de respaldo cuando la respuesta inicial no permite conocer el tamaño
/// total (206 sin `Content-Range` utilizable).
const FAR_PROBE_START: u64 = 1536 * 1024;
/// Longitud de la sonda de respaldo.
const FAR_PROBE_LEN: u64 = 64 * 1024;

/// Resultado de una sonda Range: status HTTP y tamaño total declarado por la
/// respuesta (`Content-Range`), si lo trae.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct RangeProbe {
    status: u16,
    total: Option<u64>,
}

/// Tamaño declarado en el parámetro `clen` de la URL, como respaldo cuando la
/// respuesta inicial no trae `Content-Range`.
fn content_length_from_url(url: &str) -> Option<u64> {
    url.split("clen=")
        .nth(1)
        .and_then(|value| value.split('&').next())
        .and_then(|value| value.parse().ok())
}

/// Opciones de construcción del proveedor.
#[derive(Debug, Clone, Default)]
pub struct YoutubeOptions {
    /// Ignorar los proxies del entorno (`PROXY_ENABLED=false`): todos los
    /// clientes HTTP internos se construyen con `.no_proxy()`.
    pub disable_env_proxy: bool,
    /// Ubicación privada del caché cuando el host no usa rutas XDG (Android).
    pub cache_dir: Option<std::path::PathBuf>,
}

pub struct YoutubeProvider {
    client: RustyPipe,
    /// Cliente pre-signed para verificar que una URL de stream responde antes
    /// de comprometer la reproducción (ver [`YoutubeProvider::stream_url_ok`]).
    http: reqwest::Client,
    /// Cliente dedicado a la verificación de streams: timeouts cortos para que
    /// un candidato muerto falle en segundos, no en los 15s del cliente general.
    verify: reqwest::Client,
    /// Cliente preferido para la siguiente resolución, alternando entre
    /// Android (ANDROID_VR) e iOS. YouTube bloquea streams por cliente de
    /// forma intermitente, así que rotar primario reparte los aciertos.
    next_primary: std::sync::atomic::AtomicU8,
    /// Caché en memoria de streams ya resueltos (`video_id` → stream + TTL).
    /// El stream se re-verifica con el GET rápido antes de reutilizarse: una
    /// URL muerta se descarta sola y cae a la resolución completa.
    stream_cache: Arc<tokio::sync::Mutex<HashMap<String, CachedStream>>>,
    /// Resoluciones en curso por `video_id`: un segundo `Play` del mismo video
    /// espera el resultado del primero en vez de duplicar toda la ronda (y
    /// arriesgar el anti-bot con peticiones encadenadas).
    inflight: Arc<InflightRegistry>,
    metadata_cache: MetadataCache,
}

/// Resultado de una resolución de stream compartido entre hilos concurrentes
/// (`Ok(None)` = video sin audio; `Err(msg)` = error de resolución).
type ResolveOutcome = Result<Option<String>, CategorizedFail>;

/// Registro de resoluciones en curso (`video_id` → estado compartido): cada
/// entrada es el `Arc<Mutex<Option<ResolveOutcome>>>` que rellena el hilo
/// "resolver" y que esperan los hilos concurrentes del mismo video.
type InflightRegistry =
    tokio::sync::Mutex<HashMap<String, Arc<tokio::sync::Mutex<Option<ResolveOutcome>>>>>;

/// Removes this task's in-flight entry when the future is dropped.
///
/// <p>The resolver wraps provider calls in `tokio::time::timeout`. Dropping the
/// future used to skip the explicit cleanup, leaving a dead entry that made the
/// next play of the same video wait the full inflight timeout. A guard makes
/// cancellation leave no trace, without holding the registry across an await.
struct InflightCleanup {
    registry: Arc<InflightRegistry>,
    video_id: String,
    shared: Arc<tokio::sync::Mutex<Option<ResolveOutcome>>>,
}

impl Drop for InflightCleanup {
    fn drop(&mut self) {
        if let Ok(mut inflight) = self.registry.try_lock() {
            if inflight
                .get(&self.video_id)
                .is_some_and(|entry| Arc::ptr_eq(entry, &self.shared))
            {
                inflight.remove(&self.video_id);
            }
            return;
        }
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            let registry = self.registry.clone();
            let video_id = self.video_id.clone();
            let shared = self.shared.clone();
            handle.spawn(async move {
                let mut inflight = registry.lock().await;
                if inflight
                    .get(&video_id)
                    .is_some_and(|entry| Arc::ptr_eq(entry, &shared))
                {
                    inflight.remove(&video_id);
                }
            });
        }
    }
}

/// Entrada de la caché de streams.
struct CachedStream {
    url: String,
    expires_at: Instant,
}

impl std::fmt::Debug for YoutubeProvider {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("YoutubeProvider").finish_non_exhaustive()
    }
}

impl YoutubeProvider {
    pub fn new() -> Self {
        Self::with_options(YoutubeOptions::default())
    }

    /// Construye el proveedor con opciones (política de proxy).
    pub fn with_options(options: YoutubeOptions) -> Self {
        // Asegura el directorio de caché de rustypipe (usage en write).
        let cache_dir = options.cache_dir.unwrap_or_else(cache_dir);
        let _ = std::fs::create_dir_all(&cache_dir);
        let metadata_cache = MetadataCache::new(cache_dir.join("track_metadata"));
        let builder =
            RustyPipe::builder().storage_dir(cache_dir.to_str().unwrap_or("data/youtube"));
        #[cfg(all(feature = "android", feature = "youtube"))]
        let builder = builder.po_token_provider(super::android::po_token_provider());
        let client = builder.build().expect("cliente rustypipe válido");
        let apply_proxy = |b: reqwest::ClientBuilder| {
            if options.disable_env_proxy {
                b.no_proxy()
            } else {
                b
            }
        };
        let http = apply_proxy(
            reqwest::Client::builder()
                .connect_timeout(Duration::from_secs(10))
                .timeout(Duration::from_secs(15)),
        )
        .build()
        .expect("cliente http válido");
        let verify = apply_proxy(
            reqwest::Client::builder()
                .connect_timeout(Duration::from_secs(3))
                .timeout(VERIFY_TIMEOUT),
        )
        .build()
        .expect("cliente de verificación válido");
        Self {
            client,
            http,
            verify,
            next_primary: std::sync::atomic::AtomicU8::new(0),
            stream_cache: Arc::new(tokio::sync::Mutex::new(HashMap::new())),
            inflight: Arc::new(tokio::sync::Mutex::new(HashMap::new())),
            metadata_cache,
        }
    }

    /// Pide los recomendados de un video (fetch puntual desde YTM). Las letras
    /// ya no vienen de YouTube Music: el karaoke usa solo LRCLIB (`syncedLyrics`).
    async fn fetch_related(&self, video_id: &str) -> Vec<Track> {
        let details = match self.client.query().music_details(video_id).await {
            Ok(d) => d,
            Err(_) => return Vec::new(),
        };

        let related = match details.related_id {
            Some(id) => match self.client.query().music_related(id).await {
                Ok(related) => related.tracks.into_iter().map(|t| map_track(&t)).collect(),
                Err(_) => Vec::new(),
            },
            None => Vec::new(),
        };

        // Algunas canciones vienen sin tab Related (o el browse devuelve
        // vacío): se cae a la radio automática del video (RDAMVM<id>), que
        // siempre responde con canciones afines.
        if related.is_empty() {
            if let Ok(radio) = self.client.query().music_radio_track(video_id).await {
                return radio.items.into_iter().map(|t| map_track(&t)).collect();
            }
        }

        related
    }

    /// Comprueba que la URL del stream responde a la MISMA descarga que hará
    /// el motor de reproducción: contexto de cabeceras + `Range` cerrado.
    ///
    /// Tres sondas:
    ///   1. `bytes=0-1023`: el stream vive y sirve rangos (206). Su
    ///      `Content-Range` da el tamaño real aunque la URL no traiga `clen`.
    ///   2. `bytes=512K..min(total,1M)-1`: el prefijo del primer MiB está
    ///      servible.
    ///   3. último byte del archivo (solo si `total > 1 MiB`): es la prueba
    ///      exacta del techo posicional. Si la cola responde 206, cualquier
    ///      ventana que el motor pida antes también; si responde 403, la URL
    ///      solo serviría un prefijo. La sonda fija de 1.5 MiB no cubría
    ///      archivos de 1,1–1,6 MiB, que se cortaban a los ~65 s.
    async fn stream_url_ok(&self, url: &str) -> bool {
        self.stream_check(url).await.is_ok()
    }

    /// Verifies a candidate and preserves WHY it was rejected.
    ///
    /// <p>A 403 on the FIRST probe is the anti-bot/IP-ban signal. A 403 on a
    /// later range after the initial 206 is different: the URL already proved
    /// it serves this file, so rejecting the prefix/tail means this particular
    /// URL is positionally restricted. Classifying it as `StreamRestricted`
    /// keeps a per-URL cap from tripping the provider-wide circuit breaker.
    async fn stream_check(&self, url: &str) -> Result<(), CategorizedFail> {
        let first = self
            .range_probe(url, 0, 1023)
            .await
            .map_err(CategorizedFail::from_reqwest)?;
        if first.status != 206 {
            return Err(CategorizedFail::from_status(first.status, "sonda inicial"));
        }
        let Some(total) = first.total.or_else(|| content_length_from_url(url)) else {
            // Sin tamaño no se puede ubicar la cola: sonda de respaldo.
            let probe = self
                .range_probe(url, FAR_PROBE_START, FAR_PROBE_START + FAR_PROBE_LEN - 1)
                .await
                .map_err(CategorizedFail::from_reqwest)?;
            return if probe.status == 206 {
                Ok(())
            } else {
                Err(CategorizedFail::from_range_status(
                    probe.status,
                    "sonda de respaldo",
                ))
            };
        };

        let prefix_end = total.saturating_sub(1).min(CAP_FLOOR - 1);
        if PREFIX_PROBE_START < prefix_end {
            let probe = self
                .range_probe(url, PREFIX_PROBE_START, prefix_end)
                .await
                .map_err(CategorizedFail::from_reqwest)?;
            if !matches!(probe.status, 206 | 416) {
                return Err(CategorizedFail::from_range_status(
                    probe.status,
                    "sonda de prefijo",
                ));
            }
        }

        // La cola es la comprobación definitiva del techo: si el último byte
        // se sirve, el archivo completo es reproducible con cualquier ventana.
        if total > CAP_FLOOR {
            let tail = total - 1;
            let probe = self
                .range_probe(url, tail, tail)
                .await
                .map_err(CategorizedFail::from_reqwest)?;
            if probe.status != 206 {
                return Err(CategorizedFail::from_range_status(
                    probe.status,
                    "sonda de cola",
                ));
            }
        }
        Ok(())
    }

    /// GET con `Range` cerrado y contexto; devuelve status y, si la respuesta
    /// lo declara, el tamaño total del recurso (`Content-Range`). El error se
    /// conserva para distinguir un timeout de red de un rechazo del CDN.
    async fn range_probe(
        &self,
        url: &str,
        start: u64,
        end: u64,
    ) -> Result<RangeProbe, reqwest::Error> {
        let mut req = self.verify.get(url);
        for (k, v) in STREAM_HEADERS {
            req = req.header(*k, *v);
        }
        let response = req
            .header("Range", format!("bytes={start}-{end}"))
            .send()
            .await?;
        let total = response
            .headers()
            .get("content-range")
            .and_then(|value| value.to_str().ok())
            .and_then(crate::media::transport::parse_content_range)
            .and_then(|(_, _, total)| total);
        Ok(RangeProbe {
            status: response.status().as_u16(),
            total,
        })
    }

    /// Stream en caché válido para `video_id`, si existe.
    ///
    /// El stream se re-verifica con el GET rápido antes de reutilizarse: una
    /// URL muerta (caducada o bloqueada) se descarta y el siguiente intento cae
    /// a la resolución completa, que rota visitor_data/cliente.
    async fn cached_stream(&self, video_id: &str) -> Option<String> {
        let url = {
            let mut cache = self.stream_cache.lock().await;
            match cache.get(video_id) {
                Some(e) if e.expires_at >= Instant::now() => e.url.clone(),
                _ => {
                    cache.remove(video_id);
                    return None;
                }
            }
        };
        if self.stream_url_ok(&url).await {
            return Some(url);
        }
        // Drop the entry only if it is still the URL that failed: a concurrent
        // resolution may have stored a fresh one while we were probing.
        let mut cache = self.stream_cache.lock().await;
        if cache.get(video_id).is_some_and(|e| e.url == url) {
            cache.remove(video_id);
        }
        None
    }

    /// Resuelve el stream de `video_id` en segundo plano y comparte el
    /// resultado con los demás hilos que pidieran el mismo video.
    ///
    /// El primer hilo que llega es el "resolver" y rellena `shared`; los que
    /// llegan después esperan (con timeout) su resultado en vez de repetir toda
    /// la ronda de visitor/player/verificación, que encadena peticiones y
    /// arriesga el anti-bot.
    async fn shared_resolve(&self, video_id: &str) -> Result<Option<String>, CategorizedFail> {
        // Si ya hay un resolver en marcha para este video, esperar su
        // resultado (con timeout) en vez de repetir toda la ronda. Si el
        // resolver colgó (red muerta), se toma el relevo registrándose.
        {
            let inflight = self.inflight.lock().await;
            if let Some(existing) = inflight.get(video_id).cloned() {
                drop(inflight);
                let deadline = Instant::now() + INFLIGHT_TIMEOUT;
                loop {
                    let done = existing.lock().await;
                    if let Some(outcome) = done.as_ref() {
                        return Self::outcome_to_result(outcome);
                    }
                    drop(done);
                    if Instant::now() >= deadline {
                        break;
                    }
                    tokio::time::sleep(INFLIGHT_POLL).await;
                }
            }
        }
        let shared = Arc::new(tokio::sync::Mutex::new(None));
        self.inflight
            .lock()
            .await
            .insert(video_id.to_string(), shared.clone());
        let _cleanup = InflightCleanup {
            registry: self.inflight.clone(),
            video_id: video_id.to_string(),
            shared: shared.clone(),
        };

        let outcome = self.resolve_stream_inner(video_id).await;
        if let Ok(Some(url)) = &outcome {
            self.stream_cache.lock().await.insert(
                video_id.to_string(),
                CachedStream {
                    url: url.clone(),
                    expires_at: Instant::now() + STREAM_CACHE_TTL,
                },
            );
        }
        {
            let mut inflight = self.inflight.lock().await;
            if inflight
                .get(video_id)
                .is_some_and(|s| Arc::ptr_eq(s, &shared))
            {
                inflight.remove(video_id);
            }
        }
        *shared.lock().await = Some(outcome);
        let done = shared.lock().await;
        match done.as_ref() {
            Some(outcome) => Self::outcome_to_result(outcome),
            None => Ok(None),
        }
    }

    /// Clona el resultado compartido (la causa ya viaja clasificada).
    fn outcome_to_result(outcome: &ResolveOutcome) -> Result<Option<String>, CategorizedFail> {
        match outcome {
            Ok(url) => Ok(url.clone()),
            Err(fail) => Err(fail.clone()),
        }
    }

    /// Ronda completa de resolución (sin caché ni dedupe concurrente): recoge
    /// candidatos de los clientes directos en paralelo y acepta el primero que
    /// responde 2xx al GET de descarga.
    ///
    /// Orden: VISIONOS SIEMPRE primero — es el único cliente directo actual
    /// cuyas URLs no tienen el techo posicional de ~1 MiB (diagnóstico
    /// `probe_frontier`: ANDROID_VR/iOS sirven solo el prefijo; la sonda de
    /// cola de [`Self::stream_url_ok`] las descarta). Android/iOS quedan como
    /// respaldo rotando cuál va segundo, válidos solo para archivos completos
    /// por debajo del techo.
    async fn resolve_stream_inner(
        &self,
        video_id: &str,
    ) -> Result<Option<String>, CategorizedFail> {
        let second = if self
            .next_primary
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed)
            .is_multiple_of(2)
        {
            ClientType::Android
        } else {
            ClientType::Ios
        };
        let order: [ClientType; 2] = [ClientType::Visionos, second];

        let is_mp4 = |s: &rustypipe::model::AudioStream| {
            matches!(s.format, rustypipe::model::AudioFormat::M4a)
                || matches!(s.codec, rustypipe::model::AudioCodec::Mp4a)
        };
        let score = |s: &rustypipe::model::AudioStream| {
            let stereo = s.channels.is_none_or(|channels| channels <= 2);
            (is_mp4(s) as u32 * 4_000_000) + (stereo as u32 * 2_000_000) + s.bitrate.min(1_999_999)
        };

        for attempt in 0..RESOLVE_ATTEMPTS {
            // Cada intento parte de un visitor_data nuevo y lo fija en la
            // consulta: YouTube bloquea los del pool cacheado (el primer
            // intento con visitor del pool responde 403 en todos los streams),
            // y entre intentos se espera un poco porque pedir visitantes/PO
            // tokens nuevos de forma encadenada dispara el anti-bot.
            if attempt > 0 {
                tokio::time::sleep(RESOLVE_BACKOFF).await;
            }
            // Si la adquisición de visitor data falla, es sistémico (YouTube
            // bloqueando, consent, red): repetir la ronda entera N veces solo
            // dispara más peticiones inútiles. Se aborta al primer fallo y el
            // reintento lo decide el loop de reproducción (con backoff).
            let vd = self
                .client
                .query()
                .get_visitor_data(true)
                .await
                .map_err(CategorizedFail::from_rp)?;
            let query = self.client.query().visitor_data(vd);

            // Recoge los streams de audio de los clientes directos en
            // paralelo: media petición por intento. No se corta en el primero
            // que responde: sus streams pueden estar muertos aun pasando el
            // player.
            let mut candidates: Vec<(String, u32)> = Vec::new();
            let mut any_player = false;
            let mut first_fail: Option<CategorizedFail> = None;
            let first = [order[0]];
            let second = [order[1]];
            let (left, right) = tokio::join!(
                query.player_from_clients(video_id, &first),
                query.player_from_clients(video_id, &second),
            );
            for p in [left, right] {
                match p {
                    Ok(p) => {
                        if !p.audio_streams.is_empty() {
                            any_player = true;
                            for s in &p.audio_streams {
                                let pref = score(s);
                                candidates.push((s.url.clone(), pref));
                            }
                        }
                    }
                    Err(e) => {
                        // Conservar el motivo: antes se descartaba y una IP
                        // bloqueada acababa pareciendo un timeout de red.
                        if first_fail.is_none() {
                            first_fail = Some(CategorizedFail::from_rp(e));
                        }
                    }
                }
            }
            // Último recurso: player conjunto, que resuelve videos que un solo
            // cliente rechaza (sin Desktop: la deofuscación de player.js no
            // funciona con la versión actual de rustypipe).
            if !any_player {
                match query
                    .player_from_clients(
                        video_id,
                        &[ClientType::Visionos, ClientType::Android, ClientType::Ios],
                    )
                    .await
                {
                    Ok(p) => {
                        for s in &p.audio_streams {
                            let pref = score(s);
                            candidates.push((s.url.clone(), pref));
                        }
                    }
                    Err(e) => {
                        first_fail.get_or_insert_with(|| CategorizedFail::from_rp(e));
                    }
                }
            }

            if candidates.is_empty() {
                if let Some(fail) = first_fail.clone() {
                    // A provider-wide block or rate limit does not improve by
                    // asking again with a new visitor_data; a restricted URL
                    // or a transient network error can.
                    if !retry_after_failed_round(fail.category) {
                        return Err(fail);
                    }
                    if attempt + 1 >= RESOLVE_ATTEMPTS {
                        return Err(fail);
                    }
                } else {
                    // The player answered, it simply has no audio streams.
                    return Ok(None);
                }
                continue;
            }

            // Prefiere MP4/AAC estéreo (rodio/symphonia decodifica AAC pero no Opus)
            // y luego la mayor tasa de bits. Se verifican en PARALELO con
            // timeout corto y se acepta el primero que responda 2xx: un
            // candidato muerto deja de bloquear a los demás (antes cada uno
            // podía consumir los 15s del cliente general, en serie).
            candidates.sort_by_key(|c| std::cmp::Reverse(c.1));
            let mut seen = std::collections::HashSet::new();
            let candidates: Vec<String> = candidates
                .into_iter()
                .filter_map(|(url, _)| seen.insert(url.clone()).then_some(url))
                .collect();
            // Verificación por LOTES en orden de prioridad: el primer lote
            // contiene los mejores candidatos y dentro de él se acepta el
            // primero que responda bien. Un buffer_unordered global elegía
            // por orden de COMPLETACIÓN (una variante de baja calidad podía
            // ganar la carrera a la preferida).
            let mut chosen: Option<String> = None;
            let mut verify_fail: Option<CategorizedFail> = None;
            for batch in candidates.chunks(VERIFY_CONCURRENCY) {
                let checks: Vec<_> = batch
                    .iter()
                    .map(|url| {
                        let url = url.clone();
                        async move { (url.clone(), self.stream_check(&url).await) }
                    })
                    .collect();
                let results = futures_util::future::join_all(checks).await;
                for (url, check) in results {
                    match check {
                        Ok(()) => {
                            chosen = Some(url);
                            break;
                        }
                        Err(fail) => {
                            if verify_fail.is_none() {
                                verify_fail = Some(fail);
                            }
                        }
                    }
                }
                if chosen.is_some() {
                    break;
                }
            }
            if let Some(url) = chosen {
                return Ok(Some(url));
            }
            if let Some(fail) = verify_fail.or(first_fail) {
                if !retry_after_failed_round(fail.category) {
                    return Err(fail);
                }
                if attempt + 1 >= RESOLVE_ATTEMPTS {
                    return Err(fail);
                }
            }
        }

        Ok(None)
    }
}

impl Default for YoutubeProvider {
    fn default() -> Self {
        Self::new()
    }
}

/// Whether a failed resolution round is worth retrying with a fresh
/// visitor_data. Positional restrictions are per-URL (another player context
/// can produce an uncapped URL); network failures are transient. Auth/rate
/// limits are provider-wide signals and retrying them immediately would feed
/// the anti-bot block.
fn retry_after_failed_round(category: FailureCategory) -> bool {
    matches!(
        category,
        FailureCategory::Timeout
            | FailureCategory::NetworkFailure
            | FailureCategory::StreamRestricted
    )
}

/// Mapea un error de rustypipe a [`ProviderError`] (ruta de CATÁLOGO: aquí la
/// taxonomía fina no aporta; el texto conserva la operación y la causa).
fn map_error(e: rustypipe::error::Error, op: &str) -> ProviderError {
    ProviderError::Other(format!("{op}: {e}"))
}

/// Clasifica un error de rustypipe en la taxonomía estructural (ruta de
/// STREAMING). Mapeo FINO contra los tipos reales del vendored 0.11.4:
///
/// | rustypipe                              | categoría                  |
/// |----------------------------------------|----------------------------|
/// | `Http` (reqwest) con "timed out"       | Timeout                    |
/// | `Http`                                 | NetworkFailure             |
/// | `HttpStatus(401|403)`                  | AuthenticationRequired     |
/// | `HttpStatus(404)`                      | Unsupported                |
/// | `HttpStatus(429)`                      | RateLimited                |
/// | `HttpStatus(5xx)`                      | ProviderUnavailable        |
/// | `Auth(_)` (PO token / consent)         | AuthenticationRequired     |
/// | `Extraction(Unavailable{..})`          | Unsupported                |
/// | `Extraction(NotFound{..})`             | Unsupported                |
/// | `Extraction(Botguard(_))`              | AuthenticationRequired     |
/// | resto de `Extraction(_)`               | InvalidResponse            |
/// | `Other(_)`                             | Unknown                    |
pub fn classify_rp_error(e: &rustypipe::error::Error) -> FailureCategory {
    use rustypipe::error::{Error as Rp, ExtractionError as Ex};
    match e {
        Rp::Http(msg) => {
            let m = msg.to_ascii_lowercase();
            if m.contains("timed out") || m.contains("timeout") {
                FailureCategory::Timeout
            } else {
                FailureCategory::NetworkFailure
            }
        }
        Rp::HttpStatus(code, _) => classify_http_status(*code),
        Rp::Auth(_) => FailureCategory::AuthenticationRequired,
        Rp::Extraction(ex) => match ex {
            // Not every "unavailable" means the same thing. IP bans, captchas and
            // VPN blocks are anti-bot signals: retrying them immediately is what
            // turns one failed track into a provider-wide lockout. A transient
            // "try again" is a rate limit, so it keeps the longer backoff.
            Ex::Unavailable { reason, .. } => match reason {
                rustypipe::error::UnavailabilityReason::IpBan
                | rustypipe::error::UnavailabilityReason::VpnBan
                | rustypipe::error::UnavailabilityReason::Captcha => {
                    FailureCategory::AuthenticationRequired
                }
                rustypipe::error::UnavailabilityReason::TryAgain => FailureCategory::RateLimited,
                _ => FailureCategory::Unsupported,
            },
            Ex::NotFound { .. } => FailureCategory::Unsupported,
            Ex::Botguard(_) => FailureCategory::AuthenticationRequired,
            _ => FailureCategory::InvalidResponse,
        },
        Rp::Other(_) => FailureCategory::Unknown,
    }
}

/// Clasifica un status HTTP de googlevideo/YouTube.
///
/// <p>401/403 son la señal anti-bot que YouTube usa cuando el contexto o la IP
/// no le convencen; reintentarlos de inmediato empeora el bloqueo.
fn classify_http_status(status: u16) -> FailureCategory {
    match status {
        401 | 403 => FailureCategory::AuthenticationRequired,
        404 | 410 => FailureCategory::Unsupported,
        429 => FailureCategory::RateLimited,
        500..=599 => FailureCategory::ProviderUnavailable,
        _ => FailureCategory::Unknown,
    }
}

/// Fallo de resolución YA clasificado; el mensaje conserva SIEMPRE el Display
/// del error original (causa raíz preservada, spec §8).
#[derive(Debug, Clone, thiserror::Error)]
#[error("{message}")]
pub struct CategorizedFail {
    pub category: FailureCategory,
    pub message: String,
}

impl CategorizedFail {
    pub fn from_rp(e: rustypipe::error::Error) -> Self {
        let category = classify_rp_error(&e);
        Self {
            category,
            message: e.to_string(),
        }
    }

    fn from_status(status: u16, operation: &str) -> Self {
        Self {
            category: classify_http_status(status),
            message: format!("{operation}: HTTP {status}"),
        }
    }

    /// Status of a probe made AFTER the initial range succeeded. A 403 there
    /// means this URL stops serving beyond a boundary, not that the provider
    /// requires authentication or that the IP is banned.
    fn from_range_status(status: u16, operation: &str) -> Self {
        let category = if status == 403 {
            FailureCategory::StreamRestricted
        } else {
            classify_http_status(status)
        };
        Self {
            category,
            message: format!("{operation}: HTTP {status}"),
        }
    }

    fn from_reqwest(e: reqwest::Error) -> Self {
        Self {
            category: if e.is_timeout() {
                FailureCategory::Timeout
            } else {
                FailureCategory::NetworkFailure
            },
            message: e.to_string(),
        }
    }
}

/// Cabeceras de contexto que toda descarga de googlevideo debe llevar (el
/// motor reproduce con el MISMO contexto que validó la verificación).
pub fn context_headers() -> Vec<(String, String)> {
    STREAM_HEADERS
        .iter()
        .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
        .collect()
}

impl YoutubeProvider {
    /// Resuelve el mejor stream de audio del video vía clientes directos
    /// (Android/iOS) con PO tokens, verificando que el stream responde al GET
    /// real de descarga antes de devolver la URL (y rotando visitor_data si
    /// YouTube entrega streams muertos).
    ///
    /// La resolución NO se conforma con el primer cliente que responde: un
    /// cliente puede devolver un player con streams que luego dan 403 al
    /// descargar (throttling por `n` sin descifrar, típico de iOS). Se recogen
    /// candidatos de todos los clientes directos y se acepta el primero que
    /// supera la verificación [`Self::stream_url_ok`].
    pub async fn resolve_audio_url(
        &self,
        track: &Track,
    ) -> Result<Option<String>, CategorizedFail> {
        let video_id = track.external_id.as_deref().unwrap_or_default();
        if video_id.is_empty() {
            return Ok(None);
        }

        // Caché de una resolución previa válida: reproducir de nuevo el mismo
        // video (o el retry tras un 403 puntual) no repite toda la ronda.
        if let Some(url) = self.cached_stream(video_id).await {
            return Ok(Some(url));
        }
        // Resolución concurrente del mismo video: esperar al que ya va en
        // marcha en vez de duplicar las peticiones.
        self.shared_resolve(video_id).await
    }

    /// Verificación en vivo de una URL cacheada (GET sondeo con contexto):
    /// camino barato para reutilizar streams ya conocidos.
    pub async fn verify_audio_url(&self, url: &str) -> bool {
        self.stream_url_ok(url).await
    }
}

/// Projects a YouTube Music playlist search hit into provider-neutral metadata.
fn playlist_summary(playlist: rustypipe::model::MusicPlaylistItem) -> ExternalPlaylist {
    let mut summary = ExternalPlaylist::new(Source::YouTube, playlist.id);
    summary.title = if playlist.name.trim().is_empty() {
        "Lista sin título".to_string()
    } else {
        playlist.name
    };
    summary.thumbnail = best_thumbnail(&playlist.thumbnail).map(|url| Thumbnail { url });
    summary.owner = playlist.channel.map(|channel| channel.name);
    summary.track_count = playlist.track_count;
    summary
}

#[async_trait]
impl CatalogProvider for YoutubeProvider {
    fn source(&self) -> Source {
        Source::YouTube
    }

    async fn search_tracks(&self, query: &str, limit: u32) -> Result<Vec<Track>, ProviderError> {
        let result = self
            .client
            .query()
            .music_search_tracks(query)
            .await
            .map_err(|e| map_error(e, "search_tracks"))?;
        Ok(result
            .items
            .items
            .into_iter()
            .take(limit as usize)
            .map(|t| map_track(&t))
            .collect())
    }

    async fn search_artists(&self, query: &str, limit: u32) -> Result<Vec<Artist>, ProviderError> {
        let result = self
            .client
            .query()
            .music_search_artists(query)
            .await
            .map_err(|e| map_error(e, "search_artists"))?;
        Ok(result
            .items
            .items
            .into_iter()
            .take(limit as usize)
            .map(|a| {
                let mut artist = Artist::new(
                    if a.name.is_empty() {
                        "Desconocido".to_string()
                    } else {
                        a.name.clone()
                    },
                    None,
                    None,
                    best_thumbnail(&a.avatar),
                );
                artist.external_id = Some(a.id);
                artist
            })
            .collect())
    }

    async fn search_albums(&self, query: &str, limit: u32) -> Result<Vec<Album>, ProviderError> {
        let result = self
            .client
            .query()
            .music_search_albums(query)
            .await
            .map_err(|e| map_error(e, "search_albums"))?;
        Ok(result
            .items
            .items
            .into_iter()
            .take(limit as usize)
            .map(|a| {
                let mut album = Album::new(
                    a.name.clone(),
                    a.year
                        .and_then(|y| chrono::NaiveDate::from_ymd_opt(y as i32, 1, 1)),
                    best_thumbnail(&a.cover),
                    None,
                );
                album.external_id = Some(a.id.clone());
                album
            })
            .collect())
    }

    async fn search_playlists(
        &self,
        query: &str,
        limit: u32,
    ) -> Result<Vec<ExternalPlaylist>, ProviderError> {
        let result = self
            .client
            .query()
            .music_search_playlists(query, true)
            .await
            .map_err(|e| map_error(e, "search_playlists"))?;
        Ok(result
            .items
            .items
            .into_iter()
            .take(limit as usize)
            .map(playlist_summary)
            .collect())
    }

    async fn get_track(&self, external_id: &str) -> Result<Track, ProviderError> {
        if let Some(track) = self.metadata_cache.get(external_id) {
            return Ok(track);
        }
        let track = match self.client.query().music_details(external_id).await {
            Ok(details) => Ok(map_track(&details.track)),
            Err(music_error) => match self.client.query().video_details(external_id).await {
                Ok(details) => Ok(super::mapper::map_video(&details)),
                Err(video_error) => Err(ProviderError::Other(format!(
                    "metadata unavailable (Music: {}; video: {})",
                    map_error(music_error, "music_details"),
                    map_error(video_error, "video_details")
                ))),
            },
        }?;
        self.metadata_cache.put(&track);
        Ok(track)
    }

    async fn get_artist(&self, external_id: &str) -> Result<Artist, ProviderError> {
        let artist: MusicArtist = self
            .client
            .query()
            .music_artist(external_id, false)
            .await
            .map_err(|e| map_error(e, "music_artist"))?;
        let mut domain = Artist::new(
            if artist.name.is_empty() {
                "Desconocido".to_string()
            } else {
                artist.name.clone()
            },
            None,
            artist.description.clone(),
            best_thumbnail(&artist.header_image),
        );
        domain.external_id = Some(artist.id);
        Ok(domain)
    }

    /// Contenido de un artista: perfil, canciones y álbumes.
    async fn artist_content(
        &self,
        external_id: &str,
    ) -> Result<(Artist, Vec<Track>, Vec<Album>), ProviderError> {
        let artist: MusicArtist = self
            .client
            .query()
            .music_artist(external_id, false)
            .await
            .map_err(|e| map_error(e, "music_artist"))?;
        let mut domain = Artist::new(
            if artist.name.is_empty() {
                "Desconocido".to_string()
            } else {
                artist.name.clone()
            },
            None,
            artist.description.clone(),
            best_thumbnail(&artist.header_image),
        );
        domain.external_id = Some(artist.id.clone());
        let tracks: Vec<Track> = artist.tracks.iter().map(map_track).collect();
        let albums: Vec<Album> = artist
            .albums
            .iter()
            .map(|a| {
                let mut album = Album::new(
                    a.name.clone(),
                    a.year
                        .and_then(|y| chrono::NaiveDate::from_ymd_opt(y as i32, 1, 1)),
                    best_thumbnail(&a.cover),
                    None,
                );
                album.external_id = Some(a.id.clone());
                album
            })
            .collect();
        Ok((domain, tracks, albums))
    }

    async fn get_album(&self, external_id: &str) -> Result<Album, ProviderError> {
        let album: MusicAlbum = self
            .client
            .query()
            .music_album(external_id)
            .await
            .map_err(|e| map_error(e, "music_album"))?;
        let mut domain = Album::new(
            album.name.clone(),
            album
                .year
                .and_then(|y| chrono::NaiveDate::from_ymd_opt(y as i32, 1, 1)),
            best_thumbnail(&album.cover),
            None,
        );
        domain.external_id = Some(album.id.clone());
        Ok(domain)
    }

    async fn get_album_tracks(&self, external_id: &str) -> Result<Vec<Track>, ProviderError> {
        let album: MusicAlbum = self
            .client
            .query()
            .music_album(external_id)
            .await
            .map_err(|e| map_error(e, "music_album"))?;
        let album_cover = best_thumbnail(&album.cover);
        Ok(album
            .tracks
            .iter()
            .map(|item| {
                let mut track = map_track(item);
                if track.thumbnail.is_none() {
                    track.thumbnail = album_cover
                        .clone()
                        .map(|url| crate::domain::track::Thumbnail { url });
                }
                track
            })
            .collect())
    }

    async fn playlist(&self, external_id: &str) -> Result<ExternalPlaylist, ProviderError> {
        if external_id.starts_with("RD") {
            let mut paginator = self
                .client
                .query()
                .music_radio_playlist(external_id)
                .await
                .map_err(|e| map_error(e, "music_radio_playlist"))?;
            while paginator.items.len() < 500 && !paginator.is_exhausted() {
                let q = self.client.query();
                if !paginator.extend(&q).await.unwrap_or(false) {
                    break;
                }
            }
            let mut out = ExternalPlaylist::new(
                crate::domain::source::Source::YouTube,
                external_id.to_string(),
            );
            out.title = format!("Mix {external_id}");
            out.track_count = Some(paginator.items.len() as u64);
            out.tracks = paginator.items.iter().map(map_track).collect();
            return Ok(out);
        }

        let mut pl = self
            .client
            .query()
            .music_playlist(external_id)
            .await
            .map_err(|e| map_error(e, "music_playlist"))?;
        // Bounded pagination: avoid unbounded memory on very large playlists.
        while pl.tracks.items.len() < 500 && !pl.tracks.is_exhausted() {
            let q = self.client.query();
            if !pl.tracks.extend(&q).await.unwrap_or(false) {
                break;
            }
        }
        let mut out = ExternalPlaylist::new(
            crate::domain::source::Source::YouTube,
            external_id.to_string(),
        );
        out.title = pl.name;
        out.description = pl
            .description
            .as_ref()
            .map(|r| r.0.iter().map(|c| c.get_text()).collect::<String>());
        out.thumbnail =
            best_thumbnail(&pl.thumbnail).map(|url| crate::domain::track::Thumbnail { url });
        out.owner = pl.channel.as_ref().map(|c| c.name.clone());
        out.track_count = pl.track_count;
        out.tracks = pl.tracks.items.iter().map(map_track).collect();
        Ok(out)
    }

    async fn related(&self, video_id: &str) -> Result<Vec<Track>, ProviderError> {
        Ok(self.fetch_related(video_id).await)
    }

    /// Letra sincronizada (LRC) vía LRCLIB, por firma del track (título y
    /// artista, con la duración como desempate). Es la única fuente del
    /// karaoke: sin `syncedLyrics` no hay LRC. Devuelve `None` sin
    /// considerarse error cuando no hay letras o no se encuentra coincidencia.
    async fn synced_lyrics(&self, track: &Track) -> Result<Option<String>, ProviderError> {
        Ok(fetch_lrclib_lyrics(&self.http, track).await)
    }

    /// Candidatas de miniatura, de mejor a peor: primero la portada de mayor
    /// resolución que ya devuelve la API (normalmente `maxresdefault` o una
    /// imagen mayor) y después la cadena reconstruida desde el `video_id`.
    ///
    /// Reconstruir con `i.ytimg.com` cubre los tracks guardados en la base de
    /// datos (tienen `video_id` pero no portada persistida) y sirve de fallback
    /// si la URL de la API deja de responder.
    fn thumbnail_candidates(&self, track: &Track) -> Vec<String> {
        let mut urls = Vec::new();
        if let Some(t) = &track.thumbnail {
            urls.push(t.url.clone());
        }
        if let Some(id) = track.external_id.as_deref().filter(|s| !s.is_empty()) {
            for quality in THUMB_FALLBACK {
                urls.push(format!("https://i.ytimg.com/vi/{id}/{quality}.jpg"));
            }
        }
        // Deduplica conservando el primer (mejor) candidato.
        let mut seen = std::collections::HashSet::new();
        urls.retain(|u| seen.insert(u.clone()));
        urls
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::domain::track::Thumbnail as TrackThumbnail;
    use crate::media::transport::fake_server::{FakeServer, Scenario};

    fn test_provider(dir: &tempfile::TempDir) -> YoutubeProvider {
        YoutubeProvider::with_options(YoutubeOptions {
            disable_env_proxy: true,
            cache_dir: Some(dir.path().to_path_buf()),
        })
    }

    #[test]
    fn content_length_is_read_from_the_url_when_present() {
        assert_eq!(
            content_length_from_url("https://cdn/x?itag=140&clen=2395999&dur=100"),
            Some(2395999)
        );
        assert_eq!(content_length_from_url("https://cdn/x?itag=140"), None);
    }

    /// La URL del fake no trae `clen`: el total debe salir del `Content-Range`
    /// de la primera sonda para poder localizar la cola.
    #[tokio::test]
    async fn verification_uses_content_range_to_accept_a_complete_file() {
        let dir = tempfile::tempdir().unwrap();
        let provider = test_provider(&dir);
        let server = FakeServer::start(Scenario::Normal(Arc::new(vec![7; 1200 * 1024]))).await;

        assert!(provider.stream_url_ok(&server.url()).await);
    }

    /// REGRESIÓN: una URL capada a ~1,06 MiB sobre un archivo de 1,2 MiB
    /// pasaba la sonda fija de 1,5 MiB (que ni se ejecutaba por tamaño) y
    /// cortaba la reproducción en el byte 1114112. La sonda de cola debe
    /// rechazarla.
    #[tokio::test]
    async fn verification_rejects_a_capped_tail_of_a_short_file() {
        let dir = tempfile::tempdir().unwrap();
        let provider = test_provider(&dir);
        let server = FakeServer::start(Scenario::ForbiddenBeyond {
            data: Arc::new(vec![7; 1200 * 1024]),
            threshold: 1_114_112,
        })
        .await;

        assert!(!provider.stream_url_ok(&server.url()).await);
    }

    #[tokio::test]
    async fn capped_tail_is_classified_as_stream_restricted() {
        let dir = tempfile::tempdir().unwrap();
        let provider = test_provider(&dir);
        let server = FakeServer::start(Scenario::ForbiddenBeyond {
            data: Arc::new(vec![7; 1200 * 1024]),
            threshold: 1_114_112,
        })
        .await;

        let fail = provider
            .stream_check(&server.url())
            .await
            .expect_err("tail 403 should reject the URL");
        assert_eq!(fail.category, FailureCategory::StreamRestricted);
        assert!(fail.message.contains("sonda de cola"));
        assert!(fail.message.contains("403"));
    }

    #[tokio::test]
    async fn initial_403_is_classified_as_authentication_required() {
        let dir = tempfile::tempdir().unwrap();
        let provider = test_provider(&dir);
        let server = FakeServer::start(Scenario::AlwaysForbidden).await;

        let fail = provider
            .stream_check(&server.url())
            .await
            .expect_err("initial 403 should reject the URL");
        assert_eq!(fail.category, FailureCategory::AuthenticationRequired);
        assert!(fail.message.contains("sonda inicial"));
    }

    #[test]
    fn resolution_retries_restricted_urls_but_not_provider_blocks() {
        assert!(retry_after_failed_round(FailureCategory::StreamRestricted));
        assert!(retry_after_failed_round(FailureCategory::NetworkFailure));
        assert!(retry_after_failed_round(FailureCategory::Timeout));
        assert!(!retry_after_failed_round(
            FailureCategory::AuthenticationRequired
        ));
        assert!(!retry_after_failed_round(FailureCategory::RateLimited));
        assert!(!retry_after_failed_round(FailureCategory::Unsupported));
    }

    /// Un archivo que termina antes del techo no toca la región capada y debe
    /// seguir aceptándose aunque el servidor tuviera un techo declarado.
    #[tokio::test]
    async fn verification_accepts_a_file_that_ends_before_the_cap() {
        let dir = tempfile::tempdir().unwrap();
        let provider = test_provider(&dir);
        let server = FakeServer::start(Scenario::ForbiddenBeyond {
            data: Arc::new(vec![7; 900 * 1024]),
            threshold: 1_114_112,
        })
        .await;

        assert!(provider.stream_url_ok(&server.url()).await);
    }

    #[test]
    fn thumbnail_candidates_prefer_api_then_rebuild() {
        let mut track = sample_track();
        track.external_id = Some("dQw4w9WgXcQ".to_string());
        let candidates = YoutubeProvider::new().thumbnail_candidates(&track);
        assert_eq!(
            candidates,
            vec![
                "cover.jpg".to_string(),
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg".to_string(),
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg".to_string(),
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg".to_string(),
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/default.jpg".to_string(),
            ]
        );
    }

    #[test]
    fn thumbnail_candidates_fallback_without_api_cover() {
        let mut track = sample_track();
        track.thumbnail = None;
        track.external_id = Some("abc123".to_string());
        let candidates = YoutubeProvider::new().thumbnail_candidates(&track);
        assert_eq!(candidates.len(), 4);
        assert!(candidates[0].ends_with("maxresdefault.jpg"));
        assert!(candidates[3].ends_with("default.jpg"));
    }

    #[test]
    fn playlist_search_hits_keep_identity_metadata_and_largest_cover() {
        let playlist = playlist_item(
            "PL123",
            "Mezcla nocturna",
            serde_json::json!([
                {"url": "small.jpg", "width": 120, "height": 90},
                {"url": "big.jpg", "width": 720, "height": 720}
            ]),
            Some(("UC1", "Curador")),
            Some(42),
        );

        let summary = playlist_summary(playlist);
        assert_eq!(summary.external_id, "PL123");
        assert_eq!(summary.title, "Mezcla nocturna");
        assert_eq!(summary.owner.as_deref(), Some("Curador"));
        assert_eq!(summary.track_count, Some(42));
        assert_eq!(
            summary.thumbnail.as_ref().map(|t| t.url.as_str()),
            Some("big.jpg")
        );
        assert!(summary.tracks.is_empty());
    }

    #[test]
    fn playlist_search_hits_never_have_a_blank_title() {
        let playlist = playlist_item("PL404", "   ", serde_json::json!([]), None, None);

        let summary = playlist_summary(playlist);
        assert_eq!(summary.title, "Lista sin título");
        assert!(summary.thumbnail.is_none());
    }

    /// The rustypipe models are `non_exhaustive`; deserialization is the only
    /// supported way to build one outside the crate.
    fn playlist_item(
        id: &str,
        name: &str,
        thumbnail: serde_json::Value,
        channel: Option<(&str, &str)>,
        track_count: Option<u64>,
    ) -> rustypipe::model::MusicPlaylistItem {
        let channel = channel.map(|(id, name)| serde_json::json!({"id": id, "name": name}));
        serde_json::from_value(serde_json::json!({
            "id": id,
            "name": name,
            "thumbnail": thumbnail,
            "channel": channel,
            "track_count": track_count,
            "from_ytm": true,
            "is_podcast": false
        }))
        .expect("valid MusicPlaylistItem")
    }

    fn sample_track() -> Track {
        let mut track = Track::new(
            "Título".to_string(),
            vec![crate::domain::artist::Artist::new(
                "Artista".to_string(),
                None,
                None,
                None,
            )],
            Source::YouTube,
        );
        track.thumbnail = Some(TrackThumbnail {
            url: "cover.jpg".to_string(),
        });
        track
    }
}
