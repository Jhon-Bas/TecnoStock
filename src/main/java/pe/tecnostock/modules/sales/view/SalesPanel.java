package pe.tecnostock.modules.sales.view;
import pe.tecnostock.modules.sales.command.CartCommandHistory;
import pe.tecnostock.modules.sales.command.CartCommandAction;

import pe.tecnostock.modules.sales.facade.SalesFacade;

import pe.tecnostock.model.*;
import pe.tecnostock.modules.sales.service.SaleService;
import pe.tecnostock.security.Permission;
import pe.tecnostock.security.PermissionPolicy;
import pe.tecnostock.view.Styles;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableRowSorter;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.util.regex.Pattern;
import java.awt.*;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.text.NumberFormat;
import java.util.*;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Pantalla de ventas integrada al área central de MainFrame.
 * Permite armar un carrito, aplicar descuento autorizado y consultar ventas.
 */
public class SalesPanel extends JPanel {

    private static final Logger LOG = Logger.getLogger(SalesPanel.class.getName());
    private static final NumberFormat CURRENCY = NumberFormat.getCurrencyInstance(
            Locale.forLanguageTag("es-PE"));

    private record CustomerOption(Customer customer) {
        @Override public String toString() {
            return customer.getName() + " - " + customer.getDocument();
        }
    }

    private record CartLine(CommercialItem item, int quantity) {
        BigDecimal subtotal() {
            return item.getSalePrice().multiply(BigDecimal.valueOf(quantity));
        }
    }

    private final User currentUser;
    private final SalesFacade facade = new SalesFacade();

    private final JComboBox<CustomerOption> customerBox = new JComboBox<>();
    private final JTextField discountField = new JTextField("0.00", 9);
    private final JLabel lblSubtotal = new JLabel("S/ 0.00");
    private final JLabel discountLabel = new JLabel("S/ 0.00");
    private final JLabel lblTotal = new JLabel("S/ 0.00");

    private final DefaultTableModel cartModel = model(
            "Tipo", "Código", "Descripción", "Cant.", "P. unitario", "Importe");
    private final DefaultTableModel historyModel = model(
            "N.º", "Boleta", "Cliente", "Vendedor", "Fecha", "Subtotal", "Descuento", "Total", "Estado");

    private final JTable cartTable = new JTable(cartModel);
    private final JTable historyTable = new JTable(historyModel);
    private final TableRowSorter<DefaultTableModel> historySorter = new TableRowSorter<>(historyModel);
    private final JTextField sellerFilter = new JTextField(18);
    private final List<CartLine> cart = new ArrayList<>();
    private final CartCommandHistory cartHistory = new CartCommandHistory();
    private final JButton btnUndo = Styles.actionButton("Deshacer");
    private List<Sale> loadedSales = List.of();

    private final JButton addButton = Styles.actionButton("Buscar y agregar artículo");
    private final JButton removeButton = Styles.actionButton("Quitar seleccionado");
    private final JButton registerButton = Styles.actionButton("Registrar venta");
    private final JButton refreshButton = Styles.actionButton("Actualizar historial");
    private final JButton receiptButton = Styles.actionButton("Ver / imprimir boleta");

    public SalesPanel(User currentUser) {
        this.currentUser = Objects.requireNonNull(currentUser, "El usuario es obligatorio.");
        boolean canRegister = PermissionPolicy.has(
                currentUser.getRole(), Permission.REGISTER_SALES);
        boolean canView = PermissionPolicy.has(currentUser.getRole(),
                Permission.VIEW_OWN_SALES)
                || PermissionPolicy.has(currentUser.getRole(), Permission.VIEW_ALL_SALES);
        if (!canRegister && !canView) {
            throw new SecurityException("No tienes permiso para acceder a ventas.");
        }
        buildInterface();
        registerButton.setEnabled(canRegister);
        discountField.setEnabled(PermissionPolicy.has(
                currentUser.getRole(), Permission.APPLY_DISCOUNT));
        if (!canRegister) {
            addButton.setEnabled(false);
            removeButton.setEnabled(false);
            btnUndo.setEnabled(false);
            customerBox.setEnabled(false);
        }
        loadInitialData();
    }

    private static DefaultTableModel model(String... columns) {
        return new DefaultTableModel(columns, 0) {
            @Override public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
    }

    /** Organiza los componentes y conecta las acciones de la pantalla. */
    private void buildInterface() {
        setLayout(new BorderLayout(12, 12));
        setBackground(Styles.BACKGROUND);
        setBorder(new EmptyBorder(8, 8, 8, 8));

        JPanel upperPanel = new JPanel(new BorderLayout(10, 10));
        upperPanel.setOpaque(false);
        upperPanel.add(buildForm(), BorderLayout.NORTH);
        upperPanel.add(buildCart(), BorderLayout.CENTER);

        // Cada tarea aprovecha toda el área central sin perder el carrito al cambiar de pestaña.
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Nueva venta", upperPanel);
        tabs.addTab("Historial de ventas", buildHistory());
        add(tabs, BorderLayout.CENTER);

        // La boleta es el identificador comercial visible.
        historyTable.getColumnModel().getColumn(0)
                .setHeaderValue("ID");

        if (currentUser.getRole() != pe.tecnostock.model.Role.ADMIN) {
            historyTable.removeColumn(
                    historyTable.getColumnModel().getColumn(0));
        }

        historyTable.setRowSorter(historySorter);
        if (!PermissionPolicy.has(currentUser.getRole(), Permission.VIEW_ALL_SALES)) {
            historyTable.removeColumn(historyTable.getColumnModel().getColumn(
                    historyTable.convertColumnIndexToView(3)));
        }

        addButton.addActionListener(e -> openItemSelector());
        removeButton.addActionListener(e -> removeItem());
        btnUndo.addActionListener(e -> {
            if (cartHistory.undo()) refreshCart();
        });
        registerButton.setBackground(new Color(22, 163, 74));
        registerButton.setForeground(Color.WHITE);
        registerButton.setFont(
                registerButton.getFont().deriveFont(Font.BOLD)
        );

        registerButton.addActionListener(e -> registerSale());
        refreshButton.addActionListener(e -> loadHistory());
        discountField.addActionListener(e -> updateTotals());

        cartTable.setRowHeight(25);
        historyTable.setRowHeight(24);
        historyTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        receiptButton.addActionListener(e -> showSelectedReceipt());
    }

    private JPanel buildForm() {
        JPanel panel = card("Datos de la venta");
        JPanel fields = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(5, 6, 5, 6);
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridy = 0; c.gridx = 0;
        fields.add(new JLabel("Cliente:"), c);
        c.gridx = 1; c.weightx = 1;
        fields.add(customerBox, c);
        c.gridx = 2; c.weightx = 0;
        fields.add(addButton, c);

        panel.add(fields, BorderLayout.CENTER);
        return panel;
    }

    private JPanel buildCart() {
        JPanel panel = card("Detalle de la venta");
        cartTable.setFillsViewportHeight(true);
        cartTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        JScrollPane cartScroll = new JScrollPane(cartTable);
        cartScroll.setPreferredSize(new Dimension(100, 250));
        panel.add(cartScroll, BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout(10, 5));
        footer.setOpaque(false);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        actions.setOpaque(false);
        actions.add(removeButton);
        actions.add(new JLabel("Descuento (S/):"));
        discountField.setHorizontalAlignment(JTextField.RIGHT);
        actions.add(discountField);
        actions.add(registerButton);
        footer.add(actions, BorderLayout.CENTER);

        JPanel totals = new JPanel(new FlowLayout(FlowLayout.RIGHT, 16, 4));
        totals.setOpaque(false);
        totals.add(btnUndo);
        totals.add(new JLabel("Subtotal:"));
        totals.add(lblSubtotal);
        totals.add(new JLabel("Descuento:"));
        totals.add(discountLabel);
        JLabel totalTitle = new JLabel("TOTAL:");
        totalTitle.setFont(totalTitle.getFont().deriveFont(Font.BOLD));
        lblTotal.setFont(lblTotal.getFont().deriveFont(Font.BOLD, 17f));
        totals.add(totalTitle);
        totals.add(lblTotal);
        footer.add(totals, BorderLayout.SOUTH);
        panel.add(footer, BorderLayout.SOUTH);
        return panel;
    }

    private JPanel buildHistory() {
        JPanel panel = card("Historial reciente de ventas");
        historyTable.setFillsViewportHeight(true);
        JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 2));
        toolbar.setOpaque(false);
        toolbar.add(refreshButton);
        toolbar.add(receiptButton);
        JPanel header = new JPanel(new BorderLayout());
        header.setOpaque(false);
        header.add(toolbar, BorderLayout.NORTH);
        if (PermissionPolicy.has(currentUser.getRole(), Permission.VIEW_ALL_SALES)) {
            JPanel filterBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
            filterBar.setOpaque(false);
            filterBar.add(new JLabel("Vendedor:"));
            sellerFilter.setToolTipText("Nombre, apellido o usuario en las ultimas 200 ventas");
            filterBar.add(sellerFilter);
            JButton clearFilter = Styles.actionButton("Limpiar");
            clearFilter.addActionListener(e -> sellerFilter.setText(""));
            filterBar.add(clearFilter);
            filterBar.add(new JLabel("Ultimas 200 ventas"));
            sellerFilter.getDocument().addDocumentListener(new DocumentListener() {
                @Override public void insertUpdate(DocumentEvent e) { filterHistory(); }
                @Override public void removeUpdate(DocumentEvent e) { filterHistory(); }
                @Override public void changedUpdate(DocumentEvent e) { filterHistory(); }
            });
            header.add(filterBar, BorderLayout.SOUTH);
        }
        panel.add(header, BorderLayout.NORTH);
        panel.add(new JScrollPane(historyTable), BorderLayout.CENTER);
        return panel;
    }

    private JPanel card(String title) {
        JPanel p = new JPanel(new BorderLayout(8, 8));
        p.setBackground(Color.WHITE);
        p.setBorder(BorderFactory.createCompoundBorder(
                Styles.cardBorder(12, 12),
                BorderFactory.createTitledBorder(title)));
        return p;
    }

    /** Carga clientes y catálogo en segundo plano mediante la fachada. */
    private void loadInitialData() {
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        new SwingWorker<Void, Void>() {
            List<Customer> customers;
            @Override protected Void doInBackground() throws Exception {
                if (PermissionPolicy.has(currentUser.getRole(), Permission.REGISTER_SALES)) {
                    var data = facade.prepareSale(currentUser);
                    customers = data.customers();
                }
                return null;
            }
            @Override protected void done() {
                setCursor(Cursor.getDefaultCursor());
                try {
                    get();
                    if (customers != null) for (Customer customer : customers) {
                        customerBox.addItem(new CustomerOption(customer));
                    }
                    loadHistory();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    showError("Se interrumpió la carga de ventas.");
                } catch (ExecutionException ex) {
                    showError(message(ex.getCause()));
                }
            }
        }.execute();
    }

    /** Busca artículos activos en la base de datos sin bloquear el hilo de Swing. */
    private void openItemSelector() {
        if (!addButton.isEnabled()) return;
        JDialog dialog = new JDialog(SwingUtilities.getWindowAncestor(this),
                "Seleccionar producto o servicio", Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        JPanel content = new JPanel(new BorderLayout(8, 8));
        content.setBorder(new EmptyBorder(12, 12, 12, 12));
        JTextField query = new JTextField(25);
        JComboBox<String> type = new JComboBox<>(new String[]{"Todos", "Productos", "Servicios"});
        JButton search = Styles.actionButton("Buscar");
        JLabel status = new JLabel("Busca por código o nombre.");
        JPanel filters = new JPanel(new BorderLayout(6, 6));
        filters.add(new JLabel("Código o nombre:"), BorderLayout.WEST);
        filters.add(query, BorderLayout.CENTER);
        JPanel filterActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        filterActions.add(type);
        filterActions.add(search);
        filters.add(filterActions, BorderLayout.EAST);
        content.add(filters, BorderLayout.NORTH);

        DefaultTableModel results = model("Tipo", "Código", "Nombre", "Stock", "Precio");
        JTable table = new JTable(results);
        table.setRowHeight(26);
        table.setFillsViewportHeight(true);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getColumnModel().getColumn(2).setPreferredWidth(260);
        List<CommercialItem> matches = new ArrayList<>();
        content.add(new JScrollPane(table), BorderLayout.CENTER);

        JSpinner quantity = new JSpinner(new SpinnerNumberModel(1, 1, 9999, 1));
        JButton accept = Styles.actionButton("Agregar al carrito");
        JButton cancel = Styles.actionButton("Cerrar");
        accept.setEnabled(false);
        JPanel footer = new JPanel(new BorderLayout(4, 4));
        footer.add(status, BorderLayout.NORTH);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        actions.add(new JLabel("Cantidad:"));
        actions.add(quantity);
        actions.add(accept);
        actions.add(cancel);
        footer.add(actions, BorderLayout.SOUTH);
        content.add(footer, BorderLayout.SOUTH);

        Runnable runSearch = () -> {
            if (!search.isEnabled()) return;
            String text = query.getText().trim();
            int selectedType = type.getSelectedIndex();
            search.setEnabled(false);
            type.setEnabled(false);
            query.setEnabled(false);
            accept.setEnabled(false);
            table.clearSelection();
            matches.clear();
            results.setRowCount(0);
            status.setText("Buscando...");
            new SwingWorker<List<CommercialItem>, Void>() {
                @Override protected List<CommercialItem> doInBackground() throws Exception {
                    return facade.searchCatalog(currentUser, text);
                }
                @Override protected void done() {
                    if (!dialog.isDisplayable()) return;
                    try {
                        List<CommercialItem> found = get();
                        for (CommercialItem item : found) {
                            if (selectedType == 1 && item.getType() != ItemType.PRODUCT) continue;
                            if (selectedType == 2 && item.getType() != ItemType.SERVICE) continue;
                            matches.add(item);
                            results.addRow(new Object[]{item.getType(), item.getCode(),
                                    item.getName(), item instanceof Product product
                                            ? product.getCurrentStock() : "No aplica",
                                    money(item.getSalePrice())});
                        }
                        status.setText(matches.size() + " resultados. Máximo 200 por tipo; afina la búsqueda.");
                        if (!matches.isEmpty()) table.setRowSelectionInterval(0, 0);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        status.setText("Búsqueda interrumpida.");
                    } catch (ExecutionException ex) {
                        status.setText(message(ex.getCause()));
                    } finally {
                        search.setEnabled(true);
                        type.setEnabled(true);
                        query.setEnabled(true);
                        accept.setEnabled(table.getSelectedRow() >= 0);
                    }
                }
            }.execute();
        };
        table.getSelectionModel().addListSelectionListener(e ->
                accept.setEnabled(search.isEnabled() && table.getSelectedRow() >= 0));
        search.addActionListener(e -> runSearch.run());
        query.addActionListener(e -> runSearch.run());
        type.addActionListener(e -> runSearch.run());
        accept.addActionListener(e -> {
            int row = table.getSelectedRow();
            if (row < 0 || !search.isEnabled()) return;
            try {
                quantity.commitEdit();
            } catch (java.text.ParseException ex) {
                JOptionPane.showMessageDialog(dialog, "Escribe una cantidad válida.");
                return;
            }
            CommercialItem item = matches.get(table.convertRowIndexToModel(row));
            int amount = (Integer) quantity.getValue();
            if (addItem(item, amount)) dialog.dispose();
        });
        cancel.addActionListener(e -> dialog.dispose());
        dialog.setContentPane(content);
        dialog.setSize(820, 440);
        dialog.setLocationRelativeTo(this);
        dialog.getRootPane().setDefaultButton(search);
        // Se ejecuta una vez que el diálogo ya está visible.
        SwingUtilities.invokeLater(runSearch);
        dialog.setVisible(true);
    }

    /** Agrega un artículo mediante Command; el servicio verifica el stock real al vender. */
    private boolean addItem(CommercialItem item, int quantity) {
        if (item == null || !item.isActive() || quantity <= 0) {
            showError("Selecciona un artículo activo y una cantidad válida.");
            return false;
        }
        int existing = 0;
        int row = -1;
        for (int i = 0; i < cart.size(); i++) {
            CartLine line = cart.get(i);
            if (line.item().getId() == item.getId() && line.item().getType() == item.getType()) {
                existing = line.quantity();
                row = i;
                break;
            }
        }
        if (quantity > Integer.MAX_VALUE - existing) {
            showError("La cantidad es demasiado grande.");
            return false;
        }
        int totalQuantity = existing + quantity;
        if (item instanceof Product product && totalQuantity > product.getCurrentStock()) {
            showError("Stock insuficiente. Disponible: " + product.getCurrentStock()
                    + "; en el carrito: " + existing + ".");
            return false;
        }
        if (row >= 0) {
            final int index = row;
            CartLine previous = cart.get(index);
            cartHistory.execute(new CartCommandAction(
                    () -> cart.set(index, new CartLine(previous.item(), totalQuantity)),
                    () -> cart.set(index, previous)));
        } else {
            CartLine added = new CartLine(item, quantity);
            int index = cart.size();
            cartHistory.execute(new CartCommandAction(
                    () -> cart.add(added), () -> cart.remove(index)));
        }
        refreshCart();
        return true;
    }

    /** Quita la línea seleccionada mediante un comando reversible. */
    private void removeItem() {
        int row = cartTable.getSelectedRow();
        if (row < 0) {
            showError("Selecciona una línea del carrito para quitarla.");
            return;
        }
        int index = cartTable.convertRowIndexToModel(row);
        CartLine removed = cart.get(index);
        cartHistory.execute(new CartCommandAction(
                () -> cart.remove(index), () -> cart.add(index, removed)));
        refreshCart();
    }

    /** Actualiza la tabla del carrito y sus importes. */
    private void refreshCart() {
        cartModel.setRowCount(0);
        for (CartLine line : cart) {
            cartModel.addRow(new Object[]{
                    line.item().getType(), line.item().getCode(),
                    line.item().getName(), line.quantity(),
                    money(line.item().getSalePrice()), money(line.subtotal())
            });
        }
        updateTotals();
    }

    /** Lee el importe de descuento ingresado por el usuario. */
    private BigDecimal readDiscount() {
        String value = discountField.getText().trim().replace(",", ".");
        if (value.isEmpty()) return BigDecimal.ZERO;
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Escribe un descuento válido. Ejemplo: 10.50");
        }
    }

    /** Calcula y presenta los importes actuales del carrito. */
    private void updateTotals() {
        BigDecimal subtotal = cart.stream().map(CartLine::subtotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal discount;
        try {
            discount = readDiscount();
            if (discount.signum() < 0 || discount.compareTo(subtotal) > 0) {
                throw new IllegalArgumentException("El descuento debe estar entre S/ 0.00 y el subtotal.");
            }
            discountLabel.setText(money(discount));
            lblTotal.setText(money(subtotal.subtract(discount)));
        } catch (IllegalArgumentException ex) {
            discountLabel.setText("Inválido");
            lblTotal.setText(money(subtotal));
        }
        lblSubtotal.setText(money(subtotal));
    }

    /** Solicita el registro de la venta mediante la fachada en segundo plano. */
    private void registerSale() {
        CustomerOption option = (CustomerOption) customerBox.getSelectedItem();
        if (option == null) {
            showError("Registra o selecciona un cliente activo.");
            return;
        }
        if (cart.isEmpty()) {
            showError("Agrega al menos un producto o servicio.");
            return;
        }
        final BigDecimal discount;
        try {
            discount = readDiscount();
            updateTotals();
            BigDecimal subtotal = cart.stream().map(CartLine::subtotal)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (discount.signum() < 0 || discount.compareTo(subtotal) > 0) {
                throw new IllegalArgumentException("El descuento no es válido.");
            }
        } catch (IllegalArgumentException ex) {
            showError(ex.getMessage());
            return;
        }

        List<SaleService.RequestedLine> request = cart.stream()
                .map(l -> new SaleService.RequestedLine(l.item(), l.quantity())).toList();
        registerButton.setEnabled(false);
        addButton.setEnabled(false);
        removeButton.setEnabled(false);
        btnUndo.setEnabled(false);
        new SwingWorker<Sale, Void>() {
            @Override protected Sale doInBackground() throws Exception {
                return facade.registerSale(currentUser, option.customer().getId(),
                        request, discount);
            }
            @Override protected void done() {
                boolean canEdit = PermissionPolicy.has(currentUser.getRole(), Permission.REGISTER_SALES);
                addButton.setEnabled(canEdit);
                removeButton.setEnabled(canEdit);
                btnUndo.setEnabled(canEdit);
                registerButton.setEnabled(PermissionPolicy.has(
                        currentUser.getRole(), Permission.REGISTER_SALES));
                try {
                    Sale sale = get();
                    JOptionPane.showMessageDialog(SalesPanel.this,
                            "Venta registrada correctamente.\nBoleta: "
                                    + sale.getReceiptNumber() + "\nTotal: "
                                    + money(sale.getTotal()),
                            "Venta registrada", JOptionPane.INFORMATION_MESSAGE);
                    new ReceiptDialog(
                            SwingUtilities.getWindowAncestor(SalesPanel.this),
                            sale).setVisible(true);
                    cart.clear();
                    cartHistory.clear();
                    discountField.setText("0.00");
                    refreshCart();
                    loadHistory();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    showError("Se interrumpió el registro de la venta.");
                } catch (ExecutionException ex) {
                    showError(message(ex.getCause()));
                }
            }
        }.execute();
    }

    /** Consulta las ventas permitidas para el usuario autenticado. */
    /** Filtra exclusivamente las filas ya autorizadas y cargadas. */
    private void filterHistory() {
        String text = sellerFilter.getText().trim();
        historySorter.setRowFilter(text.isEmpty() ? null
                : RowFilter.regexFilter("(?iu)" + Pattern.quote(text), 3));
    }

    private void loadHistory() {
        boolean canView = PermissionPolicy.has(
                currentUser.getRole(), Permission.VIEW_OWN_SALES)
                || PermissionPolicy.has(currentUser.getRole(), Permission.VIEW_ALL_SALES);
        if (!canView) return;
        new SwingWorker<List<Sale>, Void>() {
            @Override protected List<Sale> doInBackground() throws Exception {
                return facade.listSales(currentUser);
            }
            @Override protected void done() {
                try {
                    loadedSales = get();
                    historyModel.setRowCount(0);
                    for (Sale sale : loadedSales) {
                        historyModel.addRow(new Object[]{
                                sale.getId(), sale.getReceiptNumber(),
                                sale.getCustomerName(), sale.getSellerName(), sale.getDate(),
                                money(sale.getSubtotal()), money(sale.getDiscount()),
                                money(sale.getTotal()), sale.getStatus()
                        });
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ex) {
                    showError(message(ex.getCause()));
                }
            }
        }.execute();
    }

    /** Abre el comprobante de la venta seleccionada. */
    private void showSelectedReceipt() {
        int viewRow = historyTable.getSelectedRow();
        if (viewRow < 0) {
            showError("Selecciona una venta del historial para ver su boleta.");
            return;
        }

        int modelRow = historyTable.convertRowIndexToModel(viewRow);
        if (modelRow < 0 || modelRow >= loadedSales.size()) {
            showError("No se pudo identificar la venta seleccionada.");
            return;
        }

        Sale sale = loadedSales.get(modelRow);
        new ReceiptDialog(
                SwingUtilities.getWindowAncestor(this), sale).setVisible(true);
    }

    private static String money(BigDecimal value) {
        return CURRENCY.format(value == null ? BigDecimal.ZERO : value);
    }

    private void showError(String text) {
        JOptionPane.showMessageDialog(KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow(), text, "TecnoStock",
                JOptionPane.WARNING_MESSAGE);
    }

    private static String message(Throwable error) {
        if (error instanceof IllegalArgumentException || error instanceof SecurityException) {
            return error.getMessage();
        }
        LOG.log(Level.WARNING, "Error en el módulo de ventas", error);
        return "No se pudo completar la operación. Revisa la conexión y los datos.";
    }
}