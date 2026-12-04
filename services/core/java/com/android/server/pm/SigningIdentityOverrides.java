/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.pm;

import android.annotation.Nullable;
import android.content.pm.Signature;
import android.content.pm.SigningDetails;
import android.util.Slog;

import java.security.MessageDigest;
import java.util.Base64;
import java.util.Set;

/**
 * Signing identity overrides for patched apps that keep the original package name.
 *
 * A patched YouTube or Google Photos (root apk, no GmsCore support) keeps the original
 * package name but can't be signed with Google's key, so Google Play services refuse it and
 * the app crashes or loses its Google features. When such an apk is signed with our own release
 * key (and only then), the package manager records and reports the app's original Google signing
 * certificates instead, exactly as the stock app has them (v3.1 key rotation lineage). YouTube
 * and Photos share the same Google signing identity.
 *
 * The apk signature itself is still fully verified: the override is applied to the
 * already-verified result and only for the exact package + signer pair below, so no other
 * apk can claim the Google identity. Keep the release key private: anyone holding it could
 * sign an apk that this device treats as Google's YouTube or Photos.
 */
final class SigningIdentityOverrides {
    private static final String TAG = "SigningIdentityOverride";

    /** Packages signed with the Google identity below in their stock form. */
    private static final Set<String> PACKAGES = Set.of(
            "com.google.android.youtube",
            "com.google.android.apps.photos");

    /** SHA-256 of our release signing certificate (github.com/murikbmx/morphe-module). */
    private static final String OWN_CERT_SHA256 =
            "9259900f6d7714b5b4635e9458d56ff5d052fcee6ed7324f57283bb51b3935e2";

    /** YouTube's original signer up to API 32, SHA-256 3d7a1223...8f994a. */
    private static final String YOUTUBE_OLD_CERT =
            "MIICUjCCAbsCBEk0mH4wDQYJKoZIhvcNAQEEBQAwcDELMAkGA1UEBhMCVVMxCzAJBgNVBAgT"
            + "AkNBMRYwFAYDVQQHEw1Nb3VudGFpbiBWaWV3MRQwEgYDVQQKEwtHb29nbGUsIEluYzEUMBIG"
            + "A1UECxMLR29vZ2xlLCBJbmMxEDAOBgNVBAMTB1Vua25vd24wHhcNMDgxMjAyMDIwNzU4WhcN"
            + "MzYwNDE5MDIwNzU4WjBwMQswCQYDVQQGEwJVUzELMAkGA1UECBMCQ0ExFjAUBgNVBAcTDU1v"
            + "dW50YWluIFZpZXcxFDASBgNVBAoTC0dvb2dsZSwgSW5jMRQwEgYDVQQLEwtHb29nbGUsIElu"
            + "YzEQMA4GA1UEAxMHVW5rbm93bjCBnzANBgkqhkiG9w0BAQEFAAOBjQAwgYkCgYEAn0gDGZD5"
            + "sUcmOE4EU9GPjAu/jcd7JQSksSB8TGxEurwArcZhD6a2qy2oDjPy7vFrJqP2uFua+sqQn/u+"
            + "s/TJT36BIqeY4OunXO090in6c2X0FRZBWqnBYX3Vg84Zuuigu9iF/BeptL0mQIBRIarbk3fe"
            + "tAATOBQYiC7FIoL8WA0CAwEAATANBgkqhkiG9w0BAQQFAAOBgQBAhmae1jHaQ4Td0GHSJuBz"
            + "uYzEuZ34teS+njy+l1Aeg98cb6lZwM5gXE/SrG0chM7eIEdsurGb6PIgOv93F61lLY/MiQcI"
            + "0SFtqERXWSZJ4OnTxLtM9Y2hnbHU/EG8uVhPZOZfQQ0FKf1baIOMFB0Km9HbEZHLKg33kOoM"
            + "sS2zpA==";

    /** YouTube's current signer (API 33+), SHA-256 5aad2bee...9cb0c6. */
    private static final String YOUTUBE_NEW_CERT =
            "MIIFyTCCA7GgAwIBAgIVALVXapvO2j9TShEL5SCzpSMHD2/8MA0GCSqGSIb3DQEBCwUAMHQx"
            + "CzAJBgNVBAYTAlVTMRMwEQYDVQQIEwpDYWxpZm9ybmlhMRYwFAYDVQQHEw1Nb3VudGFpbiBW"
            + "aWV3MRQwEgYDVQQKEwtHb29nbGUgSW5jLjEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMH"
            + "QW5kcm9pZDAgFw0yMTAxMTIwMTI5NTJaGA8yMDUxMDExMjAxMjk1MlowdDELMAkGA1UEBhMC"
            + "VVMxEzARBgNVBAgTCkNhbGlmb3JuaWExFjAUBgNVBAcTDU1vdW50YWluIFZpZXcxFDASBgNV"
            + "BAoTC0dvb2dsZSBJbmMuMRAwDgYDVQQLEwdBbmRyb2lkMRAwDgYDVQQDEwdBbmRyb2lkMIIC"
            + "IjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEAzASiQcgMurz0M5xBJpRxvmpoGPKDdoqe"
            + "Y9D2Nu3JENrgKJIKKnc9Lpb0BV4WjwUwRQcOnGL6kCQegUlbs+gtgKv8mylDVMNBIJVOMoOG"
            + "i/FKYK4/9MvBwphLsIzDROFRcD5NNWM4pC0EdPQBC2bhEzvruBBXYtzIIUXjqVPSKu6sH5c8"
            + "Lh32QRSEPxs3QF+q0n/iVfpY0V6ilINRVGymjhlHsvt72f+E5uUN/mAQU6RygDYJdHRzK3fT"
            + "q5CdCHVZUEu9csDBrWe0c1OX3BYd8v1AB1kNqnChzfk8f2d01KCV79s2yO1Wc0gp4VMgDXUg"
            + "lnnaR4NMZ/jX55SDdroblgl1AqnIUkeukHWMzxNrFCRwpf29ORvDsuzzadI6EoJgkw+rrwuZ"
            + "/VNx1lWfrTq1siUiM1HYEOZ/S1eMKH0O9mYa3lxuj+NxNuLC1rDJvCI8os8FEzxtYYD7jSUp"
            + "znKq4RoCOiqSQM2padIe/iefZqyEs976YNqUY1UIwTrsviM5OvAPobXBepw08O8AtNnV5Fus"
            + "VChPnpHhbiBkYj3pQ8r+yHzmlByMWms7eLpqmTBznfuWTQh1r5lW+e2E57epV+wHsWsr505D"
            + "9B+PgMvApMhM4IzRvH6xq27qgbIyD6yveBYr1XyoGVtOjTFFhaIGjzsG6RG7fzCiwqkX+I2g"
            + "gPcCAwEAAaNQME4wDAYDVR0TBAUwAwEB/zAdBgNVHQ4EFgQUmbuVs5WzKANDXUme4tSNFcG4"
            + "7sswHwYDVR0jBBgwFoAUmbuVs5WzKANDXUme4tSNFcG47sswDQYJKoZIhvcNAQELBQADggIB"
            + "AIb9r+kq7pa9RONwSHuE6l4Ots8GkP6RGNDoKiL4w+QS9aW8WUtmUmFNmDpeh9D0MDEBDJd/"
            + "3E5c4AJm2hK4vdqaZxDmjaXn8Wr8UI8MxFMyZPuziIuvlaCJX0MdAbHughxrRTUF3Uy2MHco"
            + "KBilUkumAM5Y551lXV5hqiqrHQwYa9QZIvYabRYwGXYcbEGG90kUz6W3JqjvZgyz6kaC71Wr"
            + "k9P9/KysTRb+EqyHJ5fluxyY+VUjJ3lWgQrsHsIhk5KeANeA6XXfRsoQKnQUgfDmac/xXBPM"
            + "QcfZLp63xY7bIE9CIw75egeNAqelgLNy58Y45fw3EqRR0ZACjt5WVTiTCY9hP82g1uFF1W2w"
            + "GoxwHAV6YHBJ6jlTWh5xo5rkOyGgHLmBOiBgdj3X7pm5p+zQuBiryIvSorj2jAmDlqCCW5hG"
            + "hEnRK3D2Omp1wks7fyrykqc/Z3CwFtilGUoo1/8qo2M4WvXF24NgVXXdAAjWM4FrX4/jLueP"
            + "RibFlGppzd5hyIBWo+fFH0KdC18dEqwl5oQI+eubjNdGyJp05LGvlOZUlq3JVfLsN5Jwr51w"
            + "P2r12NE8u0Nimm+HshscaQemQhNFXCNPVi9gxVud9PhVmigK7hPj+HyciCptM0KkskvCbJUb"
            + "U32u64Ma2VegQYbHWeVu7nqqncTWVVANNXgB";

    /** Capabilities granted in the lineage (same for YouTube and Photos): all but rollback. */
    private static final int LINEAGE_FLAGS = SigningDetails.CertCapabilities.INSTALLED_DATA
            | SigningDetails.CertCapabilities.SHARED_USER_ID
            | SigningDetails.CertCapabilities.PERMISSION
            | SigningDetails.CertCapabilities.AUTH;

    private SigningIdentityOverrides() {}

    /**
     * @return the signing details to record for {@code packageName}: the original Google ones
     *         for a listed apk signed with our release key, otherwise {@code details} as is.
     */
    static SigningDetails apply(@Nullable String packageName,
            @Nullable SigningDetails details) {
        if (packageName == null || !PACKAGES.contains(packageName) || details == null) {
            return details;
        }
        final Signature[] signatures = details.getSignatures();
        if (signatures == null || signatures.length != 1
                || details.hasPastSigningCertificates()
                || !OWN_CERT_SHA256.equals(sha256(signatures[0].toByteArray()))) {
            return details;
        }
        try {
            final Signature oldCert = new Signature(Base64.getDecoder().decode(YOUTUBE_OLD_CERT));
            final Signature newCert = new Signature(Base64.getDecoder().decode(YOUTUBE_NEW_CERT));
            oldCert.setFlags(LINEAGE_FLAGS);
            newCert.setFlags(LINEAGE_FLAGS);
            final SigningDetails result = new SigningDetails(
                    new Signature[] {
                            new Signature(Base64.getDecoder().decode(YOUTUBE_NEW_CERT)) },
                    SigningDetails.SignatureSchemeVersion.SIGNING_BLOCK_V3,
                    new Signature[] { oldCert, newCert });
            Slog.i(TAG, "Using original signing identity for " + packageName);
            return result;
        } catch (Exception e) {
            Slog.e(TAG, "Failed to build signing identity for " + packageName, e);
            return details;
        }
    }

    private static String sha256(byte[] data) {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            final StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16))
                        .append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
