# MedShare
Medicine shops sell near-expiry stock to nearby shops. Demo with made-up data.

## Run
1. Install JDK 17 or newer. Check with `java -version`.
2. Unzip, open a terminal inside the `medshare` folder.
3. Run `java MedShare.java`
4. Open http://localhost:8080

## Demo logins (password: demo123)
greencross, station, riverside

Try it: log in as greencross, send a request, then log in as the seller in a second tab and accept it.

## Admin and sign up
Admin login: `admin` / `admin123`. New shops sign up with a certificate number and can log in only after the admin approves them. The admin must check the number against official records by hand. Change the demo passwords in `seed()` before any real use.

## Other devices on the same Wi-Fi
Run `java MedShare.java --lan` and open http://YOUR-COMPUTER-IP:8080. Use only on a network you trust (no HTTPS).

## Reset
Stop the server and delete `medshare.db`.

## How it works
- Backend: Java built-in HTTP server (MedShare.java), no libraries
- Frontend: web/index.html
- Storage: medshare.db, a saved Java object file (not a database)
- Passwords are salted and hashed

## Not included yet
Automatic licence checks, HTTPS, a real database, distances, a managed recall list (RC-404 is a sample).
