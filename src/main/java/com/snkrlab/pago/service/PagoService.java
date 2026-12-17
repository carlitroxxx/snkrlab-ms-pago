package com.snkrlab.pago.service;

import com.snkrlab.pago.dto.PagoRespuestaDTO;
import com.snkrlab.pago.repository.PagoRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true)
public class PagoService {
    private final PagoRepository repository;

    public PagoService(PagoRepository repository) { this.repository = repository; }

    public List<PagoRespuestaDTO> consultarPorUsuario(String usuarioId) {
        validarUsuario(usuarioId);
        return repository.findByUsuarioIdOrderByFechaDesc(usuarioId).stream().map(PagoRespuestaDTO::desde).toList();
    }

    public PagoRespuestaDTO consultarPorId(Long id, String usuarioId) {
        validarUsuario(usuarioId);
        return repository.findByIdAndUsuarioId(id, usuarioId).map(PagoRespuestaDTO::desde)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Pago no encontrado."));
    }

    public PagoRespuestaDTO consultarPorIntento(UUID intentoId, String usuarioId) {
        validarUsuario(usuarioId);
        return repository.findByIntentoId(intentoId).filter(p -> usuarioId.equals(p.getUsuarioId()))
            .map(PagoRespuestaDTO::desde)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Intento sin pago registrado."));
    }

    private void validarUsuario(String usuarioId) {
        if (usuarioId == null || usuarioId.isBlank() || usuarioId.length() > 255)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Identidad de usuario no válida.");
    }
}