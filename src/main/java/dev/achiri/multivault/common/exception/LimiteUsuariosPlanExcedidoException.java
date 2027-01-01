package dev.achiri.multivault.common.exception;

public class LimiteUsuariosPlanExcedidoException extends RuntimeException {

    public LimiteUsuariosPlanExcedidoException(int activeUsers, int maxUsers) {
        super("El plan alcanzó el máximo de usuarios activos: " + activeUsers
                + " de un máximo de " + maxUsers);
    }

    public LimiteUsuariosPlanExcedidoException() {
        super("El plan alcanzó el máximo de usuarios activos permitidos");
    }
}
