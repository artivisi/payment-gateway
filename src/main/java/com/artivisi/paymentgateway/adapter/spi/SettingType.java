package com.artivisi.paymentgateway.adapter.spi;

/** How an adapter setting's text value is checked before an escrow may use it. */
public enum SettingType {
    /** Any non-blank text. */
    STRING,
    /** A whole number. */
    INTEGER,
    /** An ISO-8601 duration, e.g. {@code PT5M}. */
    DURATION,
    /** One of {@link SettingSpec#allowed()}. */
    ENUM,
    /** A PEM-encoded X.509 public key. */
    PEM_PUBLIC_KEY
}
