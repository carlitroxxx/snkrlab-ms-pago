package com.snkrlab.pago.webpay;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Serializa la reserva de intentos en Pago, también para llamadas directas autenticadas. */
@Component
public class UsuarioPagoGuard {
    private final EntityManager em;

    public UsuarioPagoGuard(EntityManager em) { this.em = em; }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reservar(String usuario) {
        // El upsert toma bloqueo exclusivo también cuando la fila ya existe.
        em.createNativeQuery("INSERT INTO pago_usuario_guard (usuario_id) VALUES (:usuario) ON DUPLICATE KEY UPDATE usuario_id=usuario_id")
            .setParameter("usuario", usuario).executeUpdate();
        em.createNativeQuery("SELECT usuario_id FROM pago_usuario_guard WHERE usuario_id=:usuario FOR UPDATE")
            .setParameter("usuario", usuario).getSingleResult();
    }
}
