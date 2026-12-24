use std::env;
use std::path::PathBuf;

const OPUS_CELT_SOURCES: &[&str] = &[
    "celt/bands.c",
    "celt/celt.c",
    "celt/celt_encoder.c",
    "celt/celt_decoder.c",
    "celt/cwrs.c",
    "celt/entcode.c",
    "celt/entdec.c",
    "celt/entenc.c",
    "celt/kiss_fft.c",
    "celt/laplace.c",
    "celt/mathops.c",
    "celt/mdct.c",
    "celt/modes.c",
    "celt/pitch.c",
    "celt/celt_lpc.c",
    "celt/quant_bands.c",
    "celt/rate.c",
    "celt/vq.c",
];

const OPUS_SILK_SOURCES: &[&str] = &[
    "silk/CNG.c",
    "silk/code_signs.c",
    "silk/init_decoder.c",
    "silk/decode_core.c",
    "silk/decode_frame.c",
    "silk/decode_parameters.c",
    "silk/decode_indices.c",
    "silk/decode_pulses.c",
    "silk/decoder_set_fs.c",
    "silk/dec_API.c",
    "silk/enc_API.c",
    "silk/encode_indices.c",
    "silk/encode_pulses.c",
    "silk/gain_quant.c",
    "silk/interpolate.c",
    "silk/LP_variable_cutoff.c",
    "silk/NLSF_decode.c",
    "silk/NSQ.c",
    "silk/NSQ_del_dec.c",
    "silk/PLC.c",
    "silk/shell_coder.c",
    "silk/tables_gain.c",
    "silk/tables_LTP.c",
    "silk/tables_NLSF_CB_NB_MB.c",
    "silk/tables_NLSF_CB_WB.c",
    "silk/tables_other.c",
    "silk/tables_pitch_lag.c",
    "silk/tables_pulses_per_block.c",
    "silk/VAD.c",
    "silk/control_audio_bandwidth.c",
    "silk/quant_LTP_gains.c",
    "silk/VQ_WMat_EC.c",
    "silk/HP_variable_cutoff.c",
    "silk/NLSF_encode.c",
    "silk/NLSF_VQ.c",
    "silk/NLSF_unpack.c",
    "silk/NLSF_del_dec_quant.c",
    "silk/process_NLSFs.c",
    "silk/stereo_LR_to_MS.c",
    "silk/stereo_MS_to_LR.c",
    "silk/check_control_input.c",
    "silk/control_SNR.c",
    "silk/init_encoder.c",
    "silk/control_codec.c",
    "silk/A2NLSF.c",
    "silk/ana_filt_bank_1.c",
    "silk/biquad_alt.c",
    "silk/bwexpander_32.c",
    "silk/bwexpander.c",
    "silk/debug.c",
    "silk/decode_pitch.c",
    "silk/inner_prod_aligned.c",
    "silk/lin2log.c",
    "silk/log2lin.c",
    "silk/LPC_analysis_filter.c",
    "silk/LPC_fit.c",
    "silk/LPC_inv_pred_gain.c",
    "silk/table_LSF_cos.c",
    "silk/NLSF2A.c",
    "silk/NLSF_stabilize.c",
    "silk/NLSF_VQ_weights_laroia.c",
    "silk/pitch_est_tables.c",
    "silk/resampler.c",
    "silk/resampler_down2_3.c",
    "silk/resampler_down2.c",
    "silk/resampler_private_AR2.c",
    "silk/resampler_private_down_FIR.c",
    "silk/resampler_private_IIR_FIR.c",
    "silk/resampler_private_up2_HQ.c",
    "silk/resampler_rom.c",
    "silk/sigm_Q15.c",
    "silk/sort.c",
    "silk/sum_sqr_shift.c",
    "silk/stereo_decode_pred.c",
    "silk/stereo_encode_pred.c",
    "silk/stereo_find_predictor.c",
    "silk/stereo_quant_pred.c",
    "silk/fixed/LTP_analysis_filter_FIX.c",
    "silk/fixed/LTP_scale_ctrl_FIX.c",
    "silk/fixed/corrMatrix_FIX.c",
    "silk/fixed/encode_frame_FIX.c",
    "silk/fixed/find_LPC_FIX.c",
    "silk/fixed/find_LTP_FIX.c",
    "silk/fixed/find_pitch_lags_FIX.c",
    "silk/fixed/find_pred_coefs_FIX.c",
    "silk/fixed/noise_shape_analysis_FIX.c",
    "silk/fixed/process_gains_FIX.c",
    "silk/fixed/regularize_correlations_FIX.c",
    "silk/fixed/residual_energy16_FIX.c",
    "silk/fixed/residual_energy_FIX.c",
    "silk/fixed/warped_autocorrelation_FIX.c",
    "silk/fixed/apply_sine_window_FIX.c",
    "silk/fixed/autocorr_FIX.c",
    "silk/fixed/burg_modified_FIX.c",
    "silk/fixed/k2a_FIX.c",
    "silk/fixed/k2a_Q16_FIX.c",
    "silk/fixed/pitch_analysis_core_FIX.c",
    "silk/fixed/vector_ops_FIX.c",
    "silk/fixed/schur64_FIX.c",
    "silk/fixed/schur_FIX.c",
];

const OPUS_SRC_SOURCES: &[&str] = &[
    "src/opus.c",
    "src/opus_decoder.c",
    "src/opus_encoder.c",
    "src/extensions.c",
    "src/repacketizer.c",
    "src/analysis.c",
    "src/mlp.c",
    "src/mlp_data.c",
];

/// NEON intrinsics for the fixed-point build (SILK_/CELT_SOURCES*_ARM_NEON_INTR in Opus' .mk files).
const OPUS_ARM_NEON_SOURCES: &[&str] = &[
    "celt/arm/celt_neon_intr.c",
    "celt/arm/pitch_neon_intr.c",
    "silk/arm/biquad_alt_neon_intr.c",
    "silk/arm/LPC_inv_pred_gain_neon_intr.c",
    "silk/arm/NSQ_del_dec_neon_intr.c",
    "silk/arm/NSQ_neon.c",
    "silk/fixed/arm/warped_autocorrelation_FIX_neon_intr.c",
];

const SPEEX_SOURCES: &[&str] = &[
    "cb_search.c",
    "exc_10_32_table.c",
    "exc_8_128_table.c",
    "filters.c",
    "gain_table.c",
    "hexc_table.c",
    "high_lsp_tables.c",
    "lsp.c",
    "ltp.c",
    "speex.c",
    "stereo.c",
    "vbr.c",
    "vq.c",
    "bits.c",
    "exc_10_16_table.c",
    "exc_20_32_table.c",
    "exc_5_256_table.c",
    "exc_5_64_table.c",
    "gain_table_lbr.c",
    "hexc_10_32_table.c",
    "lpc.c",
    "lsp_tables_nb.c",
    "modes.c",
    "modes_wb.c",
    "nb_celp.c",
    "quant_lsp.c",
    "sb_celp.c",
    "speex_callbacks.c",
    "speex_header.c",
    "window.c",
    "resample.c",
    "jitter.c",
    "preprocess.c",
    "mdf.c",
    "kiss_fft.c",
    "kiss_fftr.c",
    "fftwrap.c",
    "filterbank.c",
    "scal.c",
];

fn configure_common(build: &mut cc::Build, is_msvc: bool, is_windows: bool, is_release: bool) {
    build.warnings(false);
    if is_release {
        build.opt_level(2);
    }
    if !is_windows {
        build.flag("-fvisibility=hidden");
        build.flag("-ffunction-sections");
        build.flag("-fdata-sections");
    }
    if is_msvc {
        build.define("WIN32", None);
        build.define("inline", Some("__inline"));
    }
}

fn main() {
    println!("cargo:rerun-if-changed=csrc/audio_shim.c");
    println!("cargo:rerun-if-changed=build.rs");

    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let jni_dir = manifest_dir.join("../../humla/src/main/jni");
    let opus_dir = jni_dir.join("opus");
    let speex_dir = jni_dir.join("speex");

    let target_env = env::var("CARGO_CFG_TARGET_ENV").unwrap_or_default();
    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let target_arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap_or_default();
    let profile = env::var("PROFILE").unwrap_or_default();

    let is_msvc = target_env == "msvc";
    let is_windows = target_os == "windows";
    let is_release = profile == "release";

    // Compile shim FIRST so linker resolves mumla_* -> opus_* / speex_* in static archive order.
    let mut shim = cc::Build::new();
    configure_common(&mut shim, is_msvc, is_windows, is_release);
    shim.include(opus_dir.join("include"))
        .include(speex_dir.join("include"))
        .define("OPUS_EXPORT", Some(""))
        .define("EXPORT", Some(""))
        .file(manifest_dir.join("csrc/audio_shim.c"));
    if !is_windows {
        shim.define("__EMX__", None);
    }
    shim.compile("mumla_audio_shim");

    // Compile vendored Opus (see VENDORED.md there): fixed-point, no neural-network features
    // (ENABLE_DEEP_PLC / ENABLE_DRED / ENABLE_OSCE stay undefined, dnn/ is not vendored).
    // ENABLE_RES24 (upstream's default) also stays off: it only adds 24-bit precision our 16-bit
    // audio cannot use, and it made encoding about a fifth slower.
    let mut opus = cc::Build::new();
    configure_common(&mut opus, is_msvc, is_windows, is_release);
    opus.include(opus_dir.join("include"))
        .include(opus_dir.join("celt"))
        .include(opus_dir.join("silk"))
        .include(opus_dir.join("silk/float"))
        .include(opus_dir.join("silk/fixed"))
        .define("OPUS_BUILD", None)
        .define("FIXED_POINT", None)
        .define("ENABLE_HARDENING", None)
        .define("PACKAGE_VERSION", Some("\"1.6.1\""))
        .define("OPUS_EXPORT", Some(""));
    if is_msvc {
        opus.define("USE_ALLOCA", None);
    } else {
        opus.define("VAR_ARRAYS", None);
        opus.define("HAVE_LRINTF", Some("1"));
    }
    for rel in OPUS_CELT_SOURCES
        .iter()
        .chain(OPUS_SILK_SOURCES.iter())
        .chain(OPUS_SRC_SOURCES.iter())
    {
        opus.file(opus_dir.join(rel));
    }
    if target_os == "android" && target_arch == "arm" {
        // Every armv7 device that runs Android 8 (minSdk 26) has NEON, so it is presumed rather
        // than detected at run time. The NDK's clang already targets it by default (so the
        // compiler vectorizes the plain C as well); -mfpu states what these files rely on.
        opus.include(&opus_dir)
            .flag("-mfpu=neon")
            .define("OPUS_ARM_MAY_HAVE_NEON_INTR", None)
            .define("OPUS_ARM_PRESUME_NEON_INTR", None)
            .define("OPUS_ARM_INLINE_ASM", None)
            .define("OPUS_ARM_INLINE_EDSP", None)
            .define("OPUS_ARM_INLINE_MEDIA", None);
        for rel in OPUS_ARM_NEON_SOURCES {
            opus.file(opus_dir.join(rel));
        }
    }
    opus.compile("mumla_opus");

    // Compile vendored Speex (matches client/humla/src/main/jni/Android.mk).
    let mut speex = cc::Build::new();
    configure_common(&mut speex, is_msvc, is_windows, is_release);
    speex
        .include(speex_dir.join("include"))
        .define("USE_KISS_FFT", None)
        .define("FIXED_POINT", None)
        .define("EXPORT", Some(""));
    if !is_windows {
        speex.define("__EMX__", None);
    }
    let speex_src_dir = speex_dir.join("libspeex");
    for rel in SPEEX_SOURCES {
        speex.file(speex_src_dir.join(rel));
    }
    speex.compile("mumla_speex");

    if target_os == "android" || target_os == "linux" {
        println!("cargo:rustc-link-lib=m");
    }
}
