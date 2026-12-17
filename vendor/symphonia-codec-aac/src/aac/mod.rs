// Symphonia
// Copyright (c) 2019-2022 The Project Symphonia Developers.
//
// Previous Author: Kostya Shishkov <kostya.shiskov@gmail.com>
//
// This source file includes code originally written for the NihAV
// project. With the author's permission, it has been relicensed for,
// and ported to the Symphonia project.
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

use symphonia_core::audio::{AsAudioBufferRef, AudioBuffer, AudioBufferRef, Channels, Signal, SignalSpec};
use symphonia_core::codecs::{CodecDescriptor, CodecParameters, CODEC_TYPE_AAC};
use symphonia_core::codecs::{Decoder, DecoderOptions, FinalizeResult};
use symphonia_core::errors::{unsupported_error, Result};
use symphonia_core::formats::Packet;
use symphonia_core::io::{BitReaderLtr, FiniteBitStream, ReadBitsLtr};
use symphonia_core::support_codec;
use symphonia_core::units::Duration;

mod codebooks;
mod common;
mod cpe;
mod dsp;
mod ics;
mod window;

use crate::common::*;
use common::*;

struct M4AInfo {
    otype: M4AType,
    srate: u32,
    channels: usize,
    samples: usize,
    sbr_ps_info: Option<(u32, usize)>,
    sbr_present: bool,
    ps_present: bool,
}

impl M4AInfo {
    fn new() -> Self {
        Self {
            otype: M4AType::None,
            srate: 0,
            channels: 0,
            samples: 0,
            sbr_ps_info: Option::None,
            sbr_present: false,
            ps_present: false,
        }
    }

    fn read_object_type<B: ReadBitsLtr>(bs: &mut B) -> Result<M4AType> {
        let otypeidx = match bs.read_bits_leq32(5)? {
            idx if idx < 31 => idx as usize,
            31 => (bs.read_bits_leq32(6)? + 32) as usize,
            _ => unreachable!(),
        };

        if otypeidx >= M4A_TYPES.len() {
            Ok(M4AType::Unknown)
        }
        else {
            Ok(M4A_TYPES[otypeidx])
        }
    }

    fn read_sampling_frequency<B: ReadBitsLtr>(bs: &mut B) -> Result<u32> {
        match bs.read_bits_leq32(4)? {
            idx if idx < 15 => Ok(AAC_SAMPLE_RATES[idx as usize]),
            _ => Ok(bs.read_bits_leq32(24)?),
        }
    }

    fn read_channel_config<B: ReadBitsLtr>(bs: &mut B) -> Result<usize> {
        let chidx = bs.read_bits_leq32(4)? as usize;
        if chidx < AAC_CHANNELS.len() {
            Ok(AAC_CHANNELS[chidx])
        }
        else {
            Ok(chidx)
        }
    }

    fn read(&mut self, buf: &[u8]) -> Result<()> {
        let mut bs = BitReaderLtr::new(buf);

        self.otype = Self::read_object_type(&mut bs)?;
        self.srate = Self::read_sampling_frequency(&mut bs)?;

        validate!(self.srate > 0);

        self.channels = Self::read_channel_config(&mut bs)?;

        if (self.otype == M4AType::Sbr) || (self.otype == M4AType::PS) {
            let ext_srate = Self::read_sampling_frequency(&mut bs)?;
            self.otype = Self::read_object_type(&mut bs)?;

            let ext_chans = if self.otype == M4AType::ER_BSAC {
                Self::read_channel_config(&mut bs)?
            }
            else {
                0
            };

            self.sbr_ps_info = Some((ext_srate, ext_chans));
        }

        match self.otype {
            M4AType::Main
            | M4AType::Lc
            | M4AType::Ssr
            | M4AType::Scalable
            | M4AType::TwinVQ
            | M4AType::ER_AAC_LC
            | M4AType::ER_AAC_LTP
            | M4AType::ER_AAC_Scalable
            | M4AType::ER_TwinVQ
            | M4AType::ER_BSAC
            | M4AType::ER_AAC_LD => {
                // GASpecificConfig
                let short_frame = bs.read_bool()?;

                self.samples = if short_frame { 960 } else { 1024 };

                let depends_on_core = bs.read_bool()?;

                if depends_on_core {
                    let _delay = bs.read_bits_leq32(14)?;
                }

                let extension_flag = bs.read_bool()?;

                // GASpecificConfig: the PCE follows the core flags (not the
                // channelConfiguration field, despite common confusion).
                if self.channels == 0 {
                    let pce = read_program_config_element(&mut bs)?;
                    self.channels = pce.channels;
                }

                if (self.otype == M4AType::Scalable) || (self.otype == M4AType::ER_AAC_Scalable) {
                    let _layer = bs.read_bits_leq32(3)?;
                }

                if extension_flag {
                    if self.otype == M4AType::ER_BSAC {
                        let _num_subframes = bs.read_bits_leq32(5)? as usize;
                        let _layer_length = bs.read_bits_leq32(11)?;
                    }

                    if (self.otype == M4AType::ER_AAC_LC)
                        || (self.otype == M4AType::ER_AAC_LTP)
                        || (self.otype == M4AType::ER_AAC_Scalable)
                        || (self.otype == M4AType::ER_AAC_LD)
                    {
                        let _section_data_resilience = bs.read_bool()?;
                        let _scalefactors_resilience = bs.read_bool()?;
                        let _spectral_data_resilience = bs.read_bool()?;
                    }

                    let extension_flag3 = bs.read_bool()?;

                    if extension_flag3 {
                        return unsupported_error("aac: version3 extensions");
                    }
                }
            }
            M4AType::Celp => {
                return unsupported_error("aac: CELP config");
            }
            M4AType::Hvxc => {
                return unsupported_error("aac: HVXC config");
            }
            M4AType::Ttsi => {
                return unsupported_error("aac: TTS config");
            }
            M4AType::MainSynth
            | M4AType::WavetableSynth
            | M4AType::GeneralMIDI
            | M4AType::Algorithmic => {
                return unsupported_error("aac: structured audio config");
            }
            M4AType::ER_CELP => {
                return unsupported_error("aac: ER CELP config");
            }
            M4AType::ER_HVXC => {
                return unsupported_error("aac: ER HVXC config");
            }
            M4AType::ER_HILN | M4AType::ER_Parametric => {
                return unsupported_error("aac: parametric config");
            }
            M4AType::Ssc => {
                return unsupported_error("aac: SSC config");
            }
            M4AType::MPEGSurround => {
                // bs.ignore_bits(1)?; // sacPayloadEmbedding
                return unsupported_error("aac: MPEG Surround config");
            }
            M4AType::Layer1 | M4AType::Layer2 | M4AType::Layer3 => {
                return unsupported_error("aac: MPEG Layer 1/2/3 config");
            }
            M4AType::Dst => {
                return unsupported_error("aac: DST config");
            }
            M4AType::Als => {
                // bs.ignore_bits(5)?; // fillBits
                return unsupported_error("aac: ALS config");
            }
            M4AType::Sls | M4AType::SLSNonCore => {
                return unsupported_error("aac: SLS config");
            }
            M4AType::ER_AAC_ELD => {
                return unsupported_error("aac: ELD config");
            }
            M4AType::SMRSimple | M4AType::SMRMain => {
                return unsupported_error("aac: symbolic music config");
            }
            _ => {}
        };

        match self.otype {
            M4AType::ER_AAC_LC
            | M4AType::ER_AAC_LTP
            | M4AType::ER_AAC_Scalable
            | M4AType::ER_TwinVQ
            | M4AType::ER_BSAC
            | M4AType::ER_AAC_LD
            | M4AType::ER_CELP
            | M4AType::ER_HVXC
            | M4AType::ER_HILN
            | M4AType::ER_Parametric
            | M4AType::ER_AAC_ELD => {
                let ep_config = bs.read_bits_leq32(2)?;

                if (ep_config == 2) || (ep_config == 3) {
                    return unsupported_error("aac: error protection config");
                }
                // if ep_config == 3 {
                //     let direct_mapping = bs.read_bit()?;
                //     validate!(direct_mapping);
                // }
            }
            _ => {}
        };

        if self.sbr_ps_info.is_some() && (bs.bits_left() >= 16) {
            let sync = bs.read_bits_leq32(11)?;

            if sync == 0x2B7 {
                let ext_otype = Self::read_object_type(&mut bs)?;
                if ext_otype == M4AType::Sbr {
                    self.sbr_present = bs.read_bool()?;
                    if self.sbr_present {
                        let _ext_srate = Self::read_sampling_frequency(&mut bs)?;
                        if bs.bits_left() >= 12 {
                            let sync = bs.read_bits_leq32(11)?;
                            if sync == 0x548 {
                                self.ps_present = bs.read_bool()?;
                            }
                        }
                    }
                }
                if ext_otype == M4AType::PS {
                    self.sbr_present = bs.read_bool()?;
                    if self.sbr_present {
                        let _ext_srate = Self::read_sampling_frequency(&mut bs)?;
                    }
                    let _ext_channels = bs.read_bits_leq32(4)?;
                }
            }
        }

        Ok(())
    }
}

impl std::fmt::Display for M4AInfo {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "MPEG 4 Audio {}, {} Hz, {} channels, {} samples per frame",
            self.otype, self.srate, self.channels, self.samples
        )
    }
}

/// Advanced Audio Coding (AAC) decoder.
///
/// Implements a decoder for Advanced Audio Decoding Low-Complexity (AAC-LC) as defined in
/// ISO/IEC 13818-7 and ISO/IEC 14496-3.
pub struct AacDecoder {
    // info: NACodecInfoRef,
    m4ainfo: M4AInfo,
    pairs: Vec<cpe::ChannelPair>,
    dsp: dsp::Dsp,
    sbinfo: GASubbandInfo,
    params: CodecParameters,
    buf: AudioBuffer<f32>,
}

impl AacDecoder {
    fn set_pair(&mut self, pair_no: usize, channel: usize, pair: bool) -> Result<()> {
        if self.pairs.len() <= pair_no {
            self.pairs.push(cpe::ChannelPair::new(pair, channel, self.sbinfo));
        }
        else {
            validate!(self.pairs[pair_no].channel == channel);
            validate!(self.pairs[pair_no].is_pair == pair);
        }
        validate!(if pair { channel + 1 } else { channel } < self.m4ainfo.channels);
        Ok(())
    }

    /// Applies a PCE found in-band. With `channel_configuration = 0` this is
    /// the point where the output layout (and therefore the audio buffer)
    /// becomes known.
    fn apply_program_config(&mut self, pce: ProgramConfig) -> Result<()> {
        // The core object type is already fixed by the ASC (or taken as LC for
        // ADTS, whose profile field is not consulted). Some encoders write a
        // PCE profile other than LC even though the streams are AAC-LC, so
        // the PCE is used only for the channel layout.
        if self.m4ainfo.channels == 0 {
            let Some(layout) = map_channels(pce.channels as u32) else {
                return unsupported_error("aac: pce channel layout");
            };

            self.m4ainfo.channels = pce.channels;
            self.params.with_channels(layout);

            let spec = SignalSpec::new(self.m4ainfo.srate, layout);
            self.buf = AudioBuffer::new(self.m4ainfo.samples as Duration * 4, spec);
        }
        else {
            validate!(pce.channels == self.m4ainfo.channels);
        }

        Ok(())
    }

    fn decode_ga<B: ReadBitsLtr + FiniteBitStream>(
        &mut self,
        bs: &mut B,
        num_blocks: usize,
    ) -> Result<()> {
        let rate_idx = GASubbandInfo::find_idx(self.m4ainfo.srate);

        for block in 0..num_blocks {
            let mut cur_pair = 0;
            let mut cur_ch = 0;
            while bs.bits_left() > 3 {
                let id = bs.read_bits_leq32(3)?;

                match id {
                    0 => {
                        // ID_SCE
                        let _tag = bs.read_bits_leq32(4)?;
                        self.set_pair(cur_pair, cur_ch, false)?;
                        self.pairs[cur_pair].decode_ga_sce(bs, self.m4ainfo.otype)?;
                        cur_pair += 1;
                        cur_ch += 1;
                    }
                    1 => {
                        // ID_CPE
                        let _tag = bs.read_bits_leq32(4)?;
                        self.set_pair(cur_pair, cur_ch, true)?;
                        self.pairs[cur_pair].decode_ga_cpe(bs, self.m4ainfo.otype)?;
                        cur_pair += 1;
                        cur_ch += 2;
                    }
                    2 => {
                        // ID_CCE
                        return unsupported_error("aac: coupling channel element");
                    }
                    3 => {
                        // ID_LFE
                        let _tag = bs.read_bits_leq32(4)?;
                        self.set_pair(cur_pair, cur_ch, false)?;
                        self.pairs[cur_pair].decode_ga_sce(bs, self.m4ainfo.otype)?;
                        cur_pair += 1;
                        cur_ch += 1;
                    }
                    4 => {
                        // ID_DSE
                        let _id = bs.read_bits_leq32(4)?;
                        let align = bs.read_bool()?;
                        let mut count = bs.read_bits_leq32(8)?;
                        if count == 255 {
                            count += bs.read_bits_leq32(8)?;
                        }
                        if align {
                            bs.realign(); // ????
                        }
                        bs.ignore_bits(count * 8)?; // no SBR payload or such
                    }
                    5 => {
                        // ID_PCE
                        let pce = read_program_config_element(bs)?;
                        self.apply_program_config(pce)?;
                    }
                    6 => {
                        // ID_FIL
                        let mut count = bs.read_bits_leq32(4)? as usize;
                        if count == 15 {
                            count += bs.read_bits_leq32(8)? as usize;
                            count -= 1;
                        }
                        for _ in 0..count {
                            // ext payload
                            bs.ignore_bits(8)?;
                        }
                    }
                    7 => {
                        // ID_TERM
                        break;
                    }
                    _ => unreachable!(),
                };
            }

            // A raw_data_block is byte-aligned; without this, a packet
            // carrying multiple ADTS frames decodes the next block from a
            // bit-offset and produces garbage/errors.
            bs.realign();

            let offset = block * self.m4ainfo.samples;
            self.buf.render_reserved(Some(self.m4ainfo.samples));

            for pair in 0..cur_pair {
                self.pairs[pair].synth_audio(
                    &mut self.dsp,
                    &mut self.buf,
                    rate_idx,
                    offset,
                );
            }
        }
        Ok(())
    }

    // fn flush(&mut self) {
    //     for pair in self.pairs.iter_mut() {
    //         pair.ics[0].delay = [0.0; 1024];
    //         pair.ics[1].delay = [0.0; 1024];
    //     }
    // }

    fn decode_inner(&mut self, packet: &Packet) -> Result<()> {
        // Clear the audio output buffer.
        self.buf.clear();

        let mut bs = BitReaderLtr::new(packet.buf());

        let num_blocks = match packet.dur() / self.m4ainfo.samples as u64 {
            2..=4 => (packet.dur() / self.m4ainfo.samples as u64) as usize,
            _ => 1,
        };

        // Choose decode step based on the object type.
        match self.m4ainfo.otype {
            M4AType::Lc => self.decode_ga(&mut bs, num_blocks)?,
            _ => return unsupported_error("aac: object type"),
        }

        Ok(())
    }
}

impl Decoder for AacDecoder {
    fn try_new(params: &CodecParameters, _: &DecoderOptions) -> Result<Self> {
        // This decoder only supports AAC.
        if params.codec != CODEC_TYPE_AAC {
            return unsupported_error("aac: invalid codec type");
        }

        let mut m4ainfo = M4AInfo::new();

        // If extra data present, parse the audio specific config
        if let Some(extra_data_buf) = &params.extra_data {
            validate!(extra_data_buf.len() >= 2);
            m4ainfo.read(extra_data_buf)?;
        }
        else {
            // Otherwise, assume there is no ASC and use the codec parameters for ADTS.
            m4ainfo.otype = M4AType::Lc;
            m4ainfo.samples = 1024;

            m4ainfo.srate = match params.sample_rate {
                Some(rate) => rate,
                None => return unsupported_error("aac: sample rate is required"),
            };

            m4ainfo.channels = if let Some(channels) = params.channels {
                channels.count()
            }
            else if let Some(layout) = params.channel_layout {
                layout.into_channels().count()
            }
            else {
                // ADTS may carry `channel_configuration = 0` and describe the
                // layout in the first raw_data_block's PCE. Defer the decision
                // until decode; rodio builds its output spec from the first
                // decoded buffer, not from `codec_params`.
                0
            };
        }

        //print!("edata:"); for s in edata.iter() { print!(" {:02X}", *s);}println!("");

        if m4ainfo.otype != M4AType::Lc {
            return unsupported_error("aac: only AAC-LC core is supported");
        }
        if m4ainfo.samples != 1024 {
            return unsupported_error("aac: only 1024-sample frames are supported");
        }

        // Placeholder until the in-band PCE (if any) reveals the real layout.
        let layout = if m4ainfo.channels == 0 {
            Some(Channels::FRONT_LEFT)
        }
        else {
            let Some(layout) = map_channels(m4ainfo.channels as u32) else {
                return unsupported_error("aac: unsupported channel layout");
            };
            Some(layout)
        };
        let spec = SignalSpec::new(m4ainfo.srate, layout.unwrap());

        let duration = m4ainfo.samples as Duration;
        let srate = m4ainfo.srate;

        Ok(AacDecoder {
            m4ainfo,
            pairs: Vec::new(),
            dsp: dsp::Dsp::new(),
            sbinfo: GASubbandInfo::find(srate),
            params: params.clone(),
            buf: AudioBuffer::new(duration * 4, spec),
        })
    }

    fn reset(&mut self) {
        for pair in self.pairs.iter_mut() {
            pair.reset();
        }
    }

    fn supported_codecs() -> &'static [CodecDescriptor] {
        &[support_codec!(CODEC_TYPE_AAC, "aac", "Advanced Audio Coding")]
    }

    fn codec_params(&self) -> &CodecParameters {
        &self.params
    }

    fn decode(&mut self, packet: &Packet) -> Result<AudioBufferRef<'_>> {
        if let Err(e) = self.decode_inner(packet) {
            self.buf.clear();
            Err(e)
        }
        else {
            Ok(self.buf.as_audio_buffer_ref())
        }
    }

    fn finalize(&mut self) -> FinalizeResult {
        Default::default()
    }

    fn last_decoded(&self) -> AudioBufferRef<'_> {
        self.buf.as_audio_buffer_ref()
    }
}

#[cfg(test)]
mod tests {
    use super::M4AInfo;
    use super::M4AType;

    #[test]
    fn explicit_sbr_asc_unwraps_to_aac_lc_core() {
        let mut info = M4AInfo::new();
        info.read(&[0x2b, 0x92, 0x08, 0x00]).unwrap();

        assert_eq!(info.otype, M4AType::Lc);
        assert_eq!(info.srate, 22_050);
        assert_eq!(info.channels, 2);
        assert_eq!(info.samples, 1024);
        assert_eq!(info.sbr_ps_info, Some((44_100, 0)));
    }

    #[test]
    fn explicit_ps_asc_unwraps_to_aac_lc_core() {
        let mut info = M4AInfo::new();
        info.read(&[0xeb, 0x92, 0x08, 0x00]).unwrap();

        assert_eq!(info.otype, M4AType::Lc);
        assert_eq!(info.srate, 22_050);
        assert_eq!(info.channels, 2);
        assert_eq!(info.samples, 1024);
        assert_eq!(info.sbr_ps_info, Some((44_100, 0)));
    }
}
