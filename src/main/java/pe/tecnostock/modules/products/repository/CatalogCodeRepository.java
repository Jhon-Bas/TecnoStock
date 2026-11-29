package pe.tecnostock.modules.products.repository;

import pe.tecnostock.model.ItemType;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;

/** Genera códigos comerciales correlativos sin modificar los existentes. */
public final class CatalogCodeRepository {

    private CatalogCodeRepository() { }

    /** Busca el siguiente código disponible, incluyendo registros inactivos.
     * Debe ejecutarse dentro de la misma transacción que registra el artículo.
     */
    public static String nextCode(Connection connection, ItemType type)
            throws SQLException {
        String prefix = switch (type) {
            case PRODUCT -> "PRD-";
            case SERVICE -> "SRV-";
        };
        String pattern = prefix + "[0-9]".repeat(6);
        String sql = """
            SELECT COALESCE(MAX(CAST(SUBSTR(codigo, 5) AS INTEGER)), 0)
            FROM (
                SELECT codigo FROM productos
                UNION ALL
                SELECT codigo FROM servicios
            )
            WHERE UPPER(codigo) GLOB ?
            """;
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, pattern);
            try (var result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("No se pudo generar el código comercial.");
                }
                int next = result.getInt(1) + 1;
                if (next > 999999) {
                    throw new IllegalStateException("Se agotaron los códigos de este tipo.");
                }
                return prefix + String.format(Locale.ROOT, "%06d", next);
            }
        }
    }
}
