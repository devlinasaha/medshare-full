import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class MedShare {
    static class Shop implements Serializable { String user, name, cert, status = "Pending"; boolean admin; byte[] salt, hash; }
    static class Item implements Serializable { int id, shop, qty, sales; double price, mrp; String name, batch; LocalDate exp; }
    static class Req implements Serializable { int id, item, from, qty; String status = "Requested", when = ""; }
    static class Want implements Serializable { int shop; String name; }
    static class Data implements Serializable {
        List<Shop> shops = new ArrayList<>(); List<Item> items = new ArrayList<>();
        List<Req> reqs = new ArrayList<>(); List<Want> wants = new ArrayList<>(); int next = 1;
    }
    static class Bad extends RuntimeException { Bad(String m) { super(m); } }

    static final Path DB = Path.of("medshare.db");
    static final Set<String> RECALL = Set.of("RC-404");
    static final Map<String, Integer> sessions = new HashMap<>();
    static Data db;

    public static void main(String[] args) throws Exception {
        db = Files.exists(DB) ? load() : seed();
        save();
        boolean lan = args.length > 0 && args[0].equals("--lan");
        HttpServer s = HttpServer.create(new InetSocketAddress(lan ? "0.0.0.0" : "127.0.0.1", 8080), 0);
        s.createContext("/", MedShare::handle);
        s.start();
        System.out.println("MedShare is running at http://localhost:8080  (Ctrl+C to stop)");
    }

    static synchronized void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath();
            if (path.equals("/")) { send(x, 200, "text/html", Files.readAllBytes(Path.of("web/index.html"))); return; }
            if (!path.startsWith("/api/")) { json(x, 404, "{\"error\":\"Not found\"}"); return; }
            boolean post = x.getRequestMethod().equals("POST");
            Map<String, String> f = new HashMap<>();
            String body = new String(x.getRequestBody().readNBytes(10_000), StandardCharsets.UTF_8);
            for (String p : body.split("&")) {
                String[] kv = p.split("=", 2);
                if (kv.length == 2) f.put(dec(kv[0]), dec(kv[1]).trim());
            }
            if (post && path.equals("/api/login")) { login(x, f); return; }
            if (post && path.equals("/api/signup")) { signup(f); save(); json(x, 200, "{}"); return; }
            Integer me = sessions.get(x.getRequestHeaders().getFirst("X-Token"));
            if (me == null || !db.shops.get(me).status.equals("Approved")) { json(x, 401, "{\"error\":\"Please log in.\"}"); return; }
            if (post) { act(path.substring(5), f, me); save(); }
            json(x, 200, state(me));
        } catch (Bad e) {
            json(x, 400, "{\"error\":" + q(e.getMessage()) + "}");
        } catch (Exception e) {
            e.printStackTrace();
            json(x, 500, "{\"error\":\"Server error.\"}");
        }
    }

    static void login(HttpExchange x, Map<String, String> f) throws Exception {
        for (int i = 0; i < db.shops.size(); i++) {
            Shop s = db.shops.get(i);
            if (s.user.equals(f.get("user")) && MessageDigest.isEqual(s.hash, hash(f.getOrDefault("pass", ""), s.salt))) {
                if (!s.status.equals("Approved")) throw new Bad(s.status.equals("Pending") ? "Your shop is waiting for admin approval." : "Your shop was not approved. Contact the admin.");
                String t = UUID.randomUUID().toString();
                sessions.put(t, i);
                json(x, 200, "{\"token\":\"" + t + "\"}");
                return;
            }
        }
        json(x, 400, "{\"error\":\"Wrong username or password.\"}");
    }

    static void signup(Map<String, String> f) throws Exception {
        String name = text(f, "name"), cert = text(f, "cert").toUpperCase(), user = text(f, "user").toLowerCase(), pass = f.getOrDefault("pass", "");
        if (!user.matches("[a-z0-9_]{3,20}")) throw new Bad("Username: 3 to 20 letters, numbers or _.");
        if (!cert.matches("[A-Z0-9/ -]{5,40}")) throw new Bad("Enter a valid certificate number.");
        if (pass.length() < 8) throw new Bad("Password needs at least 8 characters.");
        if (db.shops.size() >= 500) throw new Bad("Sign up is closed.");
        for (Shop s : db.shops) {
            if (s.user.equals(user)) throw new Bad("That username is taken.");
            if (cert.equals(s.cert)) throw new Bad("That certificate number is already registered.");
        }
        db.shops.add(shop(user, name, cert, pass, "Pending"));
    }

    static Shop shop(String user, String name, String cert, String pass, String status) throws Exception {
        Shop s = new Shop(); s.user = user; s.name = name; s.cert = cert; s.status = status;
        s.salt = new byte[16]; new SecureRandom().nextBytes(s.salt); s.hash = hash(pass, s.salt);
        return s;
    }

    static void act(String what, Map<String, String> f, int me) {
        if (db.shops.get(me).admin != what.equals("verify")) throw new Bad("That action is not allowed.");
        switch (what) {
            case "verify" -> {
                int id = whole(f, "id", 1);
                String st = f.getOrDefault("do", "");
                if (id >= db.shops.size() || db.shops.get(id).admin || !(st.equals("Approved") || st.equals("Rejected"))) throw new Bad("Invalid request.");
                db.shops.get(id).status = st;
            }
            case "item" -> {
                Item i = new Item();
                i.shop = me; i.name = text(f, "name"); i.batch = text(f, "batch");
                try { i.exp = LocalDate.parse(f.getOrDefault("exp", "")); }
                catch (Exception e) { throw new Bad("Enter a valid expiry date."); }
                i.qty = whole(f, "qty", 1); i.sales = whole(f, "sales", 0);
                i.mrp = whole(f, "mrp", 1); i.price = whole(f, "price", 1);
                if (days(i) <= 0) throw new Bad("Expired medicine cannot be listed.");
                if (RECALL.contains(i.batch.toUpperCase())) throw new Bad("This batch is recalled.");
                if (i.price > i.mrp) throw new Bad("Your price cannot be above MRP.");
                if (!"on".equals(f.get("safe"))) throw new Bad("Controlled or refrigerated medicines are not allowed.");
                i.id = db.next++; db.items.add(i);
            }
            case "request" -> {
                Item i = item(whole(f, "id", 1));
                int n = whole(f, "qty", 1);
                if (i.shop == me || !sellable(i) || n > i.qty) throw new Bad("That quantity is not available.");
                Req r = new Req(); r.id = db.next++; r.item = i.id; r.from = me; r.qty = n; db.reqs.add(r);
            }
            case "reply" -> {
                int id = whole(f, "id", 1);
                Req r = db.reqs.stream().filter(v -> v.id == id).findFirst().orElseThrow(() -> new Bad("No such request."));
                Item i = item(r.item);
                String a = f.getOrDefault("do", "");
                if (r.status.equals("Requested") && i.shop == me && a.equals("accept")) {
                    if (!sellable(i) || r.qty > i.qty) throw new Bad("Not enough sellable stock.");
                    java.time.LocalDateTime at;
                    try { at = java.time.LocalDateTime.parse(f.getOrDefault("when", "")); }
                    catch (Exception e) { throw new Bad("Choose the delivery date and time."); }
                    if (!at.isAfter(java.time.LocalDateTime.now())) throw new Bad("Delivery time must be in the future.");
                    if (!at.toLocalDate().isBefore(i.exp)) throw new Bad("Delivery must be before the expiry date.");
                    r.when = at.toString();
                    i.qty -= r.qty; r.status = "Accepted";
                } else if (r.status.equals("Requested") && i.shop == me && a.equals("decline")) r.status = "Declined";
                else if (r.status.equals("Accepted") && r.from == me && a.equals("receive")) r.status = "Completed";
                else throw new Bad("That action is not allowed.");
            }
            case "want" -> { Want w = new Want(); w.shop = me; w.name = text(f, "name"); db.wants.add(w); }
            default -> throw new Bad("Unknown action.");
        }
    }

    static String state(int me) {
        if (db.shops.get(me).admin) {
            List<String> list = new ArrayList<>();
            for (int i = 0; i < db.shops.size(); i++) {
                Shop s = db.shops.get(i);
                if (!s.admin) list.add("{\"id\":" + i + ",\"name\":" + q(s.name) + ",\"user\":" + q(s.user) + ",\"cert\":" + q(s.cert) + ",\"status\":" + q(s.status) + "}");
            }
            return "{\"admin\":true,\"shop\":\"Administrator\",\"shops\":[" + String.join(",", list) + "]}";
        }
        List<String> items = new ArrayList<>(), reqs = new ArrayList<>(), wants = new ArrayList<>();
        for (Item i : db.items) {
            boolean mine = i.shop == me;
            if (!mine && !sellable(i)) continue;
            long d = days(i);
            boolean risk = mine && i.qty > i.sales * Math.max(d, 0) / 30.0;
            items.add("{\"id\":" + i.id + ",\"mine\":" + mine + ",\"shop\":" + q(db.shops.get(i.shop).name) + ",\"name\":" + q(i.name)
                + ",\"batch\":" + q(i.batch) + ",\"exp\":\"" + i.exp + "\",\"days\":" + d + ",\"qty\":" + i.qty
                + ",\"price\":" + i.price + ",\"mrp\":" + i.mrp + ",\"risk\":" + risk + "}");
        }
        double value = 0, below = 0; int units = 0;
        for (Req r : db.reqs) {
            Item i = item(r.item);
            if (r.status.equals("Completed")) { units += r.qty; value += r.qty * i.price; below += r.qty * (i.mrp - i.price); }
            if (r.from != me && i.shop != me) continue;
            reqs.add("{\"id\":" + r.id + ",\"name\":" + q(i.name) + ",\"batch\":" + q(i.batch) + ",\"qty\":" + r.qty
                + ",\"total\":" + r.qty * i.price + ",\"when\":" + q(r.when) + ",\"status\":\"" + r.status + "\",\"selling\":" + (i.shop == me)
                + ",\"seller\":" + q(db.shops.get(i.shop).name) + ",\"buyer\":" + q(db.shops.get(r.from).name) + "}");
        }
        for (Want w : db.wants) {
            boolean found = db.items.stream().anyMatch(i -> i.shop != w.shop && sellable(i) && i.name.toLowerCase().contains(w.name.toLowerCase()));
            wants.add("{\"name\":" + q(w.name) + ",\"shop\":" + q(db.shops.get(w.shop).name) + ",\"found\":" + found + "}");
        }
        return "{\"shop\":" + q(db.shops.get(me).name) + ",\"items\":[" + String.join(",", items) + "],\"reqs\":[" + String.join(",", reqs)
            + "],\"wants\":[" + String.join(",", wants) + "],\"units\":" + units + ",\"value\":" + value + ",\"below\":" + below + "}";
    }

    static long days(Item i) { return ChronoUnit.DAYS.between(LocalDate.now(), i.exp); }
    static boolean sellable(Item i) { return db.shops.get(i.shop).status.equals("Approved") && i.qty > 0 && days(i) > 0 && !RECALL.contains(i.batch.toUpperCase()); }
    static Item item(int id) { return db.items.stream().filter(i -> i.id == id).findFirst().orElseThrow(() -> new Bad("No such medicine.")); }
    static String text(Map<String, String> f, String k) {
        String v = f.getOrDefault(k, "");
        if (v.isEmpty() || v.length() > 80) throw new Bad("Check the " + k + " field.");
        return v;
    }
    static int whole(Map<String, String> f, String k, int min) {
        try { int n = Integer.parseInt(f.getOrDefault(k, "")); if (n >= min && n <= 1_000_000) return n; }
        catch (NumberFormatException e) { }
        throw new Bad("Check the " + k + " field.");
    }
    static String dec(String s) { return URLDecoder.decode(s, StandardCharsets.UTF_8); }
    static String q(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32) b.append(' ');
            else b.append(c);
        }
        return b.append('"').toString();
    }
    static void json(HttpExchange x, int code, String s) throws IOException { send(x, code, "application/json", s.getBytes(StandardCharsets.UTF_8)); }
    static void send(HttpExchange x, int code, String type, byte[] b) throws IOException {
        x.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        x.sendResponseHeaders(code, b.length);
        try (OutputStream o = x.getResponseBody()) { o.write(b); }
    }
    static byte[] hash(String p, byte[] salt) throws Exception {
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(p.toCharArray(), salt, 100_000, 256)).getEncoded();
    }
    static Data load() throws Exception {
        try (ObjectInputStream in = new ObjectInputStream(Files.newInputStream(DB))) { return (Data) in.readObject(); }
    }
    static void save() throws IOException {
        Path tmp = Path.of("medshare.tmp");
        try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(tmp))) { out.writeObject(db); }
        Files.move(tmp, DB, StandardCopyOption.REPLACE_EXISTING);
    }
    static Data seed() throws Exception {
        Data d = new Data();
        String[][] shops = {{"greencross", "Green Cross Medical"}, {"station", "Station Road Pharmacy"}, {"riverside", "Riverside Drug House"}};
        for (int k = 0; k < shops.length; k++) d.shops.add(shop(shops[k][0], shops[k][1], "WB/DL/DEMO-00" + (k + 1), "demo123", "Approved"));
        Shop admin = shop("admin", "Administrator", "", "admin123", "Approved"); admin.admin = true; d.shops.add(admin);
        Object[][] rows = {{1, "Paracetamol 500 mg strip", "PC-118", 75, 60, 14, 20, 10}, {2, "Cetirizine 10 mg strip", "CT-052", 28, 40, 9, 18, 12},
            {0, "Pantoprazole 40 mg strip", "PN-207", 55, 80, 60, 95, 15}, {1, "ORS sachet", "OR-330", 150, 100, 15, 22, 45}};
        for (Object[] r : rows) {
            Item i = new Item(); i.id = d.next++; i.shop = (int) r[0]; i.name = (String) r[1]; i.batch = (String) r[2];
            i.exp = LocalDate.now().plusDays((int) r[3]); i.qty = (int) r[4]; i.price = (int) r[5]; i.mrp = (int) r[6]; i.sales = (int) r[7];
            d.items.add(i);
        }
        return d;
    }
}
