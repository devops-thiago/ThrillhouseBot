/*
 * Copyright 2026 Thiago Gonzaga
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.thiagogonzaga.thrillhousebot.review;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Whether a dashboard address names a host a pull request's readers can open (#1666). A name is
 * compared as written and an IP literal is parsed in place, so no address ever causes a DNS lookup.
 * Loopback names ({@code localhost}, {@code *.localhost}, with or without a trailing dot), loopback
 * and unspecified IP addresses written as dotted, short, decimal, octal or hex IPv4 or as IPv6
 * (IPv4-mapped included), the {@code 0.0.0.0/8} block, an unbracketed IPv6 literal, and addresses
 * with no readable host are not reachable. Names are not IDN-decoded. A host that still contains a
 * percent sign is not reachable either: it is not decoded, and a browser does not open that
 * spelling.
 */
final class DashboardHost {

  /** One dot-separated part of a numeric IPv4 host: decimal, octal ({@code 0…}) or hex. */
  private static final Pattern IPV4_PART = Pattern.compile("0x[\\da-f]*|\\d+");

  /** The zeros a part's digits may start with after its radix prefix. */
  private static final Pattern LEADING_ZEROS = Pattern.compile("^0+");

  /** {@link #ipv4} of a host that is a name, not a number. */
  private static final long NOT_IPV4 = -2;

  /** {@link #ipv4} of a numeric host no browser accepts. */
  private static final long INVALID_IPV4 = -1;

  /** The most parts a numeric IPv4 host has. */
  private static final int IPV4_PARTS = 4;

  /** Bits in one IPv4 byte. */
  private static final int BYTE_BITS = 8;

  /** The first byte of the IPv4 loopback block, {@code 127.0.0.0/8}. */
  private static final long LOOPBACK_FIRST_BYTE = 127;

  /** The most digits a part may have before it is out of range in any radix. */
  private static final int MAX_PART_DIGITS = 11;

  private DashboardHost() {}

  /** Whether {@code base} names a host that is not loopback or unspecified. */
  static boolean isReachable(String base) {
    URI uri;
    try {
      uri = new URI(base);
    } catch (URISyntaxException _) {
      return false;
    }
    var host = uri.getHost() != null ? uri.getHost() : authorityHost(uri.getRawAuthority());
    if (host == null) {
      return false;
    }
    var name = host.toLowerCase(Locale.ROOT);
    if (name.endsWith(".")) {
      name = name.substring(0, name.length() - 1);
    }
    // A bracketed host is an IPv6 literal, zone included. The percent check below would hide the
    // zone from the literal parser, which is what rejects it.
    if (name.startsWith("[")) {
      return isReachableIpv6(name);
    }
    // One trailing dot is the DNS root. Another one left after it is not a host browsers open.
    // A percent sign is left encoded, so the name is not the host a browser would open.
    if (name.isEmpty() || name.endsWith(".") || name.indexOf('%') >= 0) {
      return false;
    }
    // An unbracketed IPv6 literal keeps a colon after a port is split off (::1, 2001:db8::1).
    // A port cannot be told from the address, so the host is not one this check can vouch for.
    if (name.indexOf(':') >= 0) {
      return false;
    }
    var ipv4 = ipv4(name);
    if (ipv4 != NOT_IPV4) {
      return isReachableIpv4(ipv4);
    }
    return !name.equals("localhost") && !name.endsWith(".localhost");
  }

  /**
   * The host in a server authority {@link URI#getHost} does not return, such as a name with an
   * underscore ({@code dash_board.corp:8080}) or a short IPv4 form ({@code 127.1}): the part after
   * any user info and before any port. {@code null} when there is no authority.
   */
  private static String authorityHost(String authority) {
    if (authority == null) {
      return null;
    }
    var host = authority.substring(authority.lastIndexOf('@') + 1);
    var port = host.lastIndexOf(':');
    return port < 0 ? host : host.substring(0, port);
  }

  /**
   * A bracketed IPv6 literal, parsed by {@link InetAddress#ofLiteral}, which never looks a name up.
   * An IPv4-mapped address comes back as its IPv4 address. A literal it does not take, a zone
   * ({@code %eth0}) included, is not reachable: a zone names an interface of the bot's machine.
   */
  private static boolean isReachableIpv6(String literal) {
    InetAddress address;
    try {
      address = InetAddress.ofLiteral(literal);
    } catch (IllegalArgumentException _) {
      return false;
    }
    return !address.isLoopbackAddress() && !address.isAnyLocalAddress();
  }

  private static boolean isReachableIpv4(long address) {
    if (address < 0) {
      return false;
    }
    var first = address >>> (BYTE_BITS * (IPV4_PARTS - 1));
    // 0.0.0.0/8 is "this network", the same class of address as 0.0.0.0.
    return first != 0 && first != LOOPBACK_FIRST_BYTE;
  }

  /**
   * The 32-bit value of a numeric IPv4 host as a browser reads it: one to four parts, each decimal,
   * octal or hex, the last filling the bytes that remain ({@code 127.1}, {@code 2130706433}). A
   * host whose last label is a number is IPv4, as the URL standard has it, so a browser opens no
   * such host that fails to parse ({@code 1.2.3.4.5}, {@code 127..1}, {@code foo.0x10}). {@link
   * #NOT_IPV4} for a name, {@link #INVALID_IPV4} for a host that does not parse.
   */
  private static long ipv4(String name) {
    var parts = name.split("\\.", -1);
    if (!IPV4_PART.matcher(parts[parts.length - 1]).matches()) {
      return NOT_IPV4;
    }
    if (parts.length > IPV4_PARTS) {
      return INVALID_IPV4;
    }
    long value = 0;
    for (int i = 0; i < parts.length - 1; i++) {
      var part = part(parts[i]);
      if (part < 0 || part > 0xFF) {
        return INVALID_IPV4;
      }
      value = (value << BYTE_BITS) | part;
    }
    var lastBits = BYTE_BITS * (IPV4_PARTS + 1 - parts.length);
    var last = part(parts[parts.length - 1]);
    if (last < 0 || last >= 1L << lastBits) {
      return INVALID_IPV4;
    }
    return (value << lastBits) | last;
  }

  /**
   * One part's value, or -1 when its digits do not fit its radix or any IPv4 address. Leading zeros
   * after the radix prefix add nothing, as in a browser: {@code 0000012} is octal 12.
   */
  private static long part(String part) {
    if (!IPV4_PART.matcher(part).matches()) {
      return -1;
    }
    var radix = 10;
    var digits = part;
    if (part.startsWith("0x")) {
      radix = 16;
      digits = part.substring(2);
      // "0x" with no digit is not a number a browser accepts. "0x000" is zero.
      if (digits.isEmpty()) {
        return -1;
      }
    } else if (part.length() > 1 && part.startsWith("0")) {
      radix = 8;
      digits = part.substring(1);
    }
    digits = LEADING_ZEROS.matcher(digits).replaceFirst("");
    if (digits.isEmpty()) {
      return 0;
    }
    if (digits.length() > MAX_PART_DIGITS) {
      return -1;
    }
    try {
      return Long.parseLong(digits, radix);
    } catch (NumberFormatException _) {
      return -1;
    }
  }
}
