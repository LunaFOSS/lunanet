package com.lunanet.app

private fun code(value: Int) = "0x" + value.toString(16).padStart(4, '0')

// RFC 8701 reserves repeated bytes ending in A. Preserve the wire value
// for these placeholders as well as types Luna doesn't recognize.
private fun named(value: Int, name: String?): String {
    val grease = value and 0x0f == 0x0a && value shr 8 == value and 255
    val label = name ?: if (grease) "GREASE" else return code(value)
    return "$label (${code(value)})"
}

internal fun tlsVersion(value: Int) = when (value) {
    0x0300 -> "SSL 3.0"
    0x0301 -> "TLS 1.0"
    0x0302 -> "TLS 1.1"
    0x0303 -> "TLS 1.2"
    0x0304 -> "TLS 1.3"
    else -> named(value, null)
}

internal fun cipherName(value: Int) = named(value, when (value) {
    0x002f -> "TLS_RSA_WITH_AES_128_CBC_SHA"
    0x0035 -> "TLS_RSA_WITH_AES_256_CBC_SHA"
    0x003c -> "TLS_RSA_WITH_AES_128_CBC_SHA256"
    0x003d -> "TLS_RSA_WITH_AES_256_CBC_SHA256"
    0x009c -> "TLS_RSA_WITH_AES_128_GCM_SHA256"
    0x009d -> "TLS_RSA_WITH_AES_256_GCM_SHA384"
    0x009e -> "TLS_DHE_RSA_WITH_AES_128_GCM_SHA256"
    0x009f -> "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384"
    0x00ff -> "TLS_EMPTY_RENEGOTIATION_INFO_SCSV"
    0x1301 -> "TLS_AES_128_GCM_SHA256"
    0x1302 -> "TLS_AES_256_GCM_SHA384"
    0x1303 -> "TLS_CHACHA20_POLY1305_SHA256"
    0x1304 -> "TLS_AES_128_CCM_SHA256"
    0x1305 -> "TLS_AES_128_CCM_8_SHA256"
    0x5600 -> "TLS_FALLBACK_SCSV"
    0xc009 -> "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA"
    0xc00a -> "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA"
    0xc013 -> "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA"
    0xc014 -> "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA"
    0xc023 -> "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256"
    0xc024 -> "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA384"
    0xc027 -> "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256"
    0xc028 -> "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384"
    0xc02b -> "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256"
    0xc02c -> "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384"
    0xc02f -> "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"
    0xc030 -> "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"
    0xcca8 -> "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256"
    0xcca9 -> "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256"
    0xccaa -> "TLS_DHE_RSA_WITH_CHACHA20_POLY1305_SHA256"
    else -> null
})

internal fun extensionName(type: Int) = named(type, when (type) {
    0 -> "server_name"
    1 -> "max_fragment_length"
    5 -> "status_request"
    10 -> "supported_groups"
    11 -> "ec_point_formats"
    13 -> "signature_algorithms"
    15 -> "heartbeat"
    16 -> "application_layer_protocol_negotiation"
    18 -> "signed_certificate_timestamp"
    19 -> "client_certificate_type"
    20 -> "server_certificate_type"
    21 -> "padding"
    22 -> "encrypt_then_mac"
    23 -> "extended_master_secret"
    27 -> "compress_certificate"
    28 -> "record_size_limit"
    34 -> "delegated_credential"
    35 -> "session_ticket"
    41 -> "pre_shared_key"
    42 -> "early_data"
    43 -> "supported_versions"
    44 -> "cookie"
    45 -> "psk_key_exchange_modes"
    47 -> "certificate_authorities"
    48 -> "oid_filters"
    49 -> "post_handshake_auth"
    50 -> "signature_algorithms_cert"
    51 -> "key_share"
    57 -> "quic_transport_parameters"
    0xfe0d -> "encrypted_client_hello"
    0xff01 -> "renegotiation_info"
    else -> null
})
