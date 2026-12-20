package com.personal.finance.security;

/** A paired phone: which device it is and whose data it may read and write. */
public record DevicePrincipal(Long deviceId, Long userId) {
}
