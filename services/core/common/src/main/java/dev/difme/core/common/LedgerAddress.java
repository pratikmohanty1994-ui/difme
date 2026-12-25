package dev.difme.core.common;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/** TigerBeetle's client takes IP addresses only; in a cluster the ledger is found by its Service's name. */
public final class LedgerAddress {
    private LedgerAddress() {}

    /** Each "host:port" (or a bare port or address, as the client allows) of a comma-separated list, with the host looked up. */
    public static String[] resolve(String addresses) {
        return Arrays.stream(addresses.split(",")).map(String::trim).map(LedgerAddress::one).toArray(String[]::new);
    }

    private static String one(String address) {
        int colon = address.lastIndexOf(':');
        if (colon < 1 || address.startsWith("[")) return address;
        try {
            InetAddress[] found = InetAddress.getAllByName(address.substring(0, colon));
            InetAddress ip = Arrays.stream(found).filter(Inet4Address.class::isInstance).findFirst().orElse(found[0]);
            String host = ip.getHostAddress();
            return (ip instanceof Inet4Address ? host : "[" + host + "]") + address.substring(colon);
        } catch (UnknownHostException e) {
            throw new IllegalStateException("the ledger's address is not known: " + address, e);
        }
    }
}
