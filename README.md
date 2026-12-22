# Enlace

Mini-app compañera de dispositivo para Astel, el asistente de Miguel.

**Qué es:** una app Android nativa pequeña que vive en el Nothing Phone 3a (A059)
de Miguel, se conecta *ella hacia fuera* con la VM del agente por Tailscale y,
con los privilegios de Shizuku, ejecuta dentro del propio móvil las operaciones
de las pasadas de dispositivo: instalar/desinstalar, lanzar apps, conceder
permisos, shell y capturas.

**Para qué:** las pasadas de dispositivo sufrían la fragilidad estructural del
puente ADB inalámbrico (Wi-Fi + Tailscale + reenviador casero: puertos que
cambian, sesiones «offline», instalaciones que mueren a mitad). Enlace elimina
la causa: el trabajo se ejecuta *dentro* del móvil y el canal reconecta solo.
ADB queda como ruta de reserva.

**Estado (22 dic 2026):** arranque. Fase 1 en curso — canal saliente y
presencia. Ver `PLAN.md` para el plan íntegro y `AGENTS.md` para el diseño,
las fases y cómo retomar el trabajo.

- Paquete: `com.marodriguezd.enlace`
- Licencia: GPL-3.0 (ver `LICENSE`)
- Repo **privada**: es, en la práctica, una llave del teléfono de Miguel.
  Solo pasará a pública si Miguel lo dice expresamente.
