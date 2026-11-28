package dev.miniswitch.kafka;

import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.security.auth.AuthenticationContext;
import org.apache.kafka.common.security.auth.KafkaPrincipal;
import org.apache.kafka.common.security.auth.KafkaPrincipalBuilder;
import org.apache.kafka.common.security.auth.KafkaPrincipalSerde;
import org.apache.kafka.common.security.auth.SaslAuthenticationContext;
import org.apache.kafka.common.security.auth.SslAuthenticationContext;
import org.apache.kafka.common.security.authenticator.DefaultKafkaPrincipalBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.security.cert.Certificate;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Principal del broker Kafka (ADR 0018, etapa 3): <b>dos factores atados entre si</b>.
 *
 * <ul>
 *   <li>Listener de clientes ({@code SASL_SSL} con certificado obligatorio): el principal es {@code User:<servicio>}
 *   solo si el usuario SCRAM es el mismo servicio que dice el SAN URI SPIFFE del certificado
 *   ({@code spiffe://mini-switch.local/svc/<servicio>}). El certificado ya lo valido TLS contra la CA de servicios (la
 *   unica en el truststore del broker). Si no coinciden, o falta alguno: {@code ANONYMOUS}, que no tiene ninguna ACL.</li>
 *   <li>Listeners solo TLS (entre brokers y controller): solo el propio broker ({@code svc/kafka}); cualquier otro
 *   certificado, aunque sea de la CA de servicios, es {@code ANONYMOUS}. Asi nadie se saltea SCRAM entrando por ahi.</li>
 * </ul>
 * La identidad sale del SAN, no del CN (el CN es texto libre). Va en el classpath del broker, sin dependencias propias.
 */
public final class SpiffePrincipalBuilder implements KafkaPrincipalBuilder, KafkaPrincipalSerde {

    private static final Logger log = LoggerFactory.getLogger(SpiffePrincipalBuilder.class);

    static final String TRUST_DOMAIN = "mini-switch.local";
    static final String BROKER = "kafka";
    private static final int SAN_URI = 6;
    private static final Pattern SERVICE = Pattern.compile(
            "spiffe://" + Pattern.quote(TRUST_DOMAIN) + "/svc/([A-Za-z0-9][A-Za-z0-9-]{0,62})");

    /** La serializacion del principal (KRaft la usa al reenviar pedidos al controller) es la estandar. */
    private final DefaultKafkaPrincipalBuilder serde = new DefaultKafkaPrincipalBuilder(null, null);

    @Override
    public KafkaPrincipal build(AuthenticationContext context) {
        if (context instanceof SaslAuthenticationContext sasl) {
            String user = sasl.server().getAuthorizationID();
            Optional<String> service = sasl.sslSession().flatMap(SpiffePrincipalBuilder::serviceOf);
            if (user != null && service.isPresent() && service.get().equals(user) && !BROKER.equals(user)) {
                return new KafkaPrincipal(KafkaPrincipal.USER_TYPE, user);
            }
            log.warn("Kafka: usuario SCRAM {} con certificado {} desde {}: no coinciden, sin permisos", user,
                    service.map(s -> "svc/" + s).orElse("sin identidad"), sasl.clientAddress());
            return KafkaPrincipal.ANONYMOUS;
        }
        if (context instanceof SslAuthenticationContext ssl) {
            Optional<String> service = serviceOf(ssl.session());
            if (service.isPresent() && BROKER.equals(service.get())) {
                return new KafkaPrincipal(KafkaPrincipal.USER_TYPE, BROKER);
            }
            log.warn("Kafka: conexion solo TLS de {} desde {} en un listener entre brokers: sin permisos",
                    service.map(s -> "svc/" + s).orElse("sin identidad"), ssl.clientAddress());
            return KafkaPrincipal.ANONYMOUS;
        }
        return KafkaPrincipal.ANONYMOUS;
    }

    /** Nombre del servicio del SAN URI SPIFFE del certificado del par: exactamente uno y de este dominio. */
    static Optional<String> serviceOf(SSLSession session) {
        Certificate[] chain;
        try {
            chain = session.getPeerCertificates();
        } catch (SSLPeerUnverifiedException e) {
            return Optional.empty();
        }
        if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate leaf)) {
            return Optional.empty();
        }
        Collection<List<?>> sans;
        try {
            sans = leaf.getSubjectAlternativeNames();
        } catch (CertificateParsingException e) {
            return Optional.empty();
        }
        if (sans == null) {
            return Optional.empty();
        }
        Optional<String> found = Optional.empty();
        for (List<?> san : sans) {
            if (san.size() == 2 && Integer.valueOf(SAN_URI).equals(san.get(0)) && san.get(1) instanceof String uri
                    && uri.startsWith("spiffe://")) {
                Matcher m = SERVICE.matcher(uri);
                if (found.isPresent() || !m.matches()) {
                    return Optional.empty(); // mas de un SPIFFE ID, o uno que no es un servicio de este dominio
                }
                found = Optional.of(m.group(1));
            }
        }
        return found;
    }

    @Override
    public byte[] serialize(KafkaPrincipal principal) throws SerializationException {
        return serde.serialize(principal);
    }

    @Override
    public KafkaPrincipal deserialize(byte[] bytes) throws SerializationException {
        return serde.deserialize(bytes);
    }
}
