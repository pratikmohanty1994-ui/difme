package dev.difme.vc.esign;

import dev.difme.vc.jose.Signer;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.xml.XMLConstants;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMValidateContext;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * The eSign XML (CCA eSign API 3.3 §3.3, §3.5): elements written directly in their Canonical XML 1.0 form (sorted
 * attributes, no declarations, start/end pairs, C14N escaping, no whitespace between elements), so the enveloped XML
 * Signature (W3C XMLDSig, Second Edition) can be made by the security module: the digest and the SignedInfo are
 * computed over text this class wrote, and only the ECDSA signature itself comes from outside. Verification uses the
 * JDK's own XMLDSig implementation, so a mistake in the writer shows up as a failed signature.
 */
public final class Xml {
    private Xml() {}

    static final String DSIG = "http://www.w3.org/2000/09/xmldsig#";
    static final String C14N = "http://www.w3.org/TR/2001/REC-xml-c14n-20010315";
    static final String ECDSA_SHA256 = "http://www.w3.org/2001/04/xmldsig-more#ecdsa-sha256";
    static final String SHA256 = "http://www.w3.org/2001/04/xmlenc#sha256";

    /** An element: attributes (sorted as C14N wants) and children (elements or text). */
    public static final class El {
        final String name;
        final TreeMap<String, String> attrs = new TreeMap<>();
        final List<Object> children = new ArrayList<>();

        public El(String name) { this.name = name; }

        public El attr(String k, String v) {
            if (v != null) attrs.put(k, v);
            return this;
        }

        public El add(El child) {
            children.add(child);
            return this;
        }

        public El text(String t) {
            children.add(t);
            return this;
        }

        public String render() {
            StringBuilder s = new StringBuilder();
            write(s);
            return s.toString();
        }

        void write(StringBuilder s) {
            s.append('<').append(name);
            String ns = attrs.get("xmlns");
            if (ns != null) s.append(" xmlns=\"").append(escAttr(ns)).append('"');
            for (Map.Entry<String, String> a : attrs.entrySet()) {
                if (a.getKey().equals("xmlns")) continue;
                s.append(' ').append(a.getKey()).append("=\"").append(escAttr(a.getValue())).append('"');
            }
            s.append('>');
            for (Object c : children) {
                if (c instanceof El e) e.write(s);
                else s.append(escText((String) c));
            }
            s.append("</").append(name).append('>');
        }
    }

    static String escText(String t) {
        return t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\r", "&#xD;");
    }

    static String escAttr(String t) {
        return t.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;").replace("\t", "&#x9;").replace("\n", "&#xA;").replace("\r", "&#xD;");
    }

    /** Appends an enveloped XML Signature (ECDSA P-256, SHA-256, inclusive C14N) made by {@code signer}, and renders the document. */
    public static String sign(El root, Signer signer, byte[] certDer) {
        if (!"ES256".equals(signer.alg())) throw new IllegalArgumentException("XMLDSig: an ES256 signer is required");
        byte[] digest = sha256(root.render().getBytes(StandardCharsets.UTF_8)); // the root without its Signature = the enveloped transform's output
        El signedInfo = new El("SignedInfo")
                .add(new El("CanonicalizationMethod").attr("Algorithm", C14N))
                .add(new El("SignatureMethod").attr("Algorithm", ECDSA_SHA256))
                .add(new El("Reference").attr("URI", "")
                        .add(new El("Transforms").add(new El("Transform").attr("Algorithm", DSIG + "enveloped-signature")))
                        .add(new El("DigestMethod").attr("Algorithm", SHA256))
                        .add(new El("DigestValue").text(Base64.getEncoder().encodeToString(digest))));
        signedInfo.attr("xmlns", DSIG); // in canonical form SignedInfo carries the namespace it inherits from Signature
        byte[] sig = signer.sign(signedInfo.render().getBytes(StandardCharsets.UTF_8)); // XMLDSig 1.1 ECDSA SignatureValue is r||s
        signedInfo.attrs.remove("xmlns");
        El signature = new El("Signature").attr("xmlns", DSIG).add(signedInfo)
                .add(new El("SignatureValue").text(Base64.getEncoder().encodeToString(sig)))
                .add(new El("KeyInfo").add(new El("X509Data").add(new El("X509Certificate").text(Base64.getEncoder().encodeToString(certDer)))));
        root.add(signature);
        try {
            return root.render();
        } finally {
            root.children.remove(signature);
        }
    }

    /** Parses without DTDs or external entities. */
    public static Document parse(String xml) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalArgumentException("unreadable XML: " + e.getMessage(), e);
        }
    }

    /**
     * Verifies the document's enveloped signature with {@code key} (the counterparty's pinned key, never the one in
     * KeyInfo) and returns the root element. The signature must be the root's last child and cover the whole document
     * (one Reference, URI "", the enveloped-signature transform only).
     */
    public static Element verify(String xml, PublicKey key) {
        Document d = parse(xml);
        Element root = d.getDocumentElement();
        NodeList sigs = d.getElementsByTagNameNS(DSIG, "Signature");
        if (sigs.getLength() != 1) throw new IllegalArgumentException("XMLDSig: exactly one Signature is required");
        Node sigNode = sigs.item(0);
        if (sigNode.getParentNode() != root || lastElement(root) != sigNode) throw new IllegalArgumentException("XMLDSig: the Signature must be the root's last child");
        try {
            XMLSignatureFactory f = XMLSignatureFactory.getInstance("DOM");
            DOMValidateContext ctx = new DOMValidateContext(key, sigNode);
            XMLSignature sig = f.unmarshalXMLSignature(ctx);
            List<?> refs = sig.getSignedInfo().getReferences();
            if (refs.size() != 1) throw new IllegalArgumentException("XMLDSig: one Reference is required");
            Reference ref = (Reference) refs.get(0);
            List<?> tr = ref.getTransforms();
            if (!"".equals(ref.getURI()) || tr.size() != 1 || !Transform.ENVELOPED.equals(((Transform) tr.get(0)).getAlgorithm()))
                throw new IllegalArgumentException("XMLDSig: the signature must cover the whole document");
            if (!sig.validate(ctx)) throw new IllegalArgumentException("XMLDSig: signature does not verify");
        } catch (javax.xml.crypto.MarshalException | javax.xml.crypto.dsig.XMLSignatureException e) {
            throw new IllegalArgumentException("XMLDSig: " + e.getMessage(), e);
        }
        return root;
    }

    static Node lastElement(Element e) {
        Node n = e.getLastChild();
        while (n != null && n.getNodeType() != Node.ELEMENT_NODE) n = n.getPreviousSibling();
        return n;
    }

    /** The first direct child element named {@code name} (no namespace), or null. */
    public static Element child(Element e, String name) {
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element c && name.equals(c.getLocalName()) && c.getNamespaceURI() == null) return c;
        return null;
    }

    public static List<Element> children(Element e, String name) {
        List<Element> out = new ArrayList<>();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element c && name.equals(c.getLocalName()) && c.getNamespaceURI() == null) out.add(c);
        return out;
    }

    static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
