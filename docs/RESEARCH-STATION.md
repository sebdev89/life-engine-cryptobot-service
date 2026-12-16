# Estación de investigación, Arena y escáner

Todo es lectura de mercado y simulación. Ningún archivo de `scripts/research` sabe mandar una orden ni usa claves.

| Pieza | Qué hace | Qué no puede hacer |
|---|---|---|
| `station.py` | Cola en disco con reintentos, recuperación, pausa y límites (`station.json`). Propone, hace revisar, actualiza la Arena, mantiene el escáner y escribe un informe diario | Correr una campaña, abrir el período reservado, operar |
| `arena.py` | USD 1.000 virtuales por estrategia, con versión del laboratorio congelada. Un día escrito no cambia: si al repetirlo da distinto, se detiene | Aprobar. Se evalúa a los 90, 180 y 365 días |
| `scanner.py` | Diferencias entre seis exchanges, triangular, funding, futuros con vencimiento y spread, netas de comisiones (`scanner.json`) | Prometer que alguien habría llegado a tiempo |
| `funding.py` | Qué habría cobrado tener la moneda y vender su perpetuo, 2020 a mayo de 2025 | Medir la desviación del futuro, un cierre forzado o la quiebra de un exchange |

Se maneja con `cryptobot-lab start|stop|pause|resume|status|report` y no arranca sola. El modelo local corre bajo `le-gpu`: si hay un juego, cede la placa
y el trabajo queda para más tarde. El lanzador la corre como unidad transitoria de systemd, con tope de memoria y procesador; si muere, systemd
termina sus procesos hijos, la levanta y el trabajo interrumpido vuelve a la cola.

**Supuestos sin confirmar:** comisiones del nivel básico tomadas de páginas de comparación. El escáner supone dinero ya disponible en los dos
lados y no descuenta retiros, impuestos ni el riesgo del exchange.

**Qué gasta presupuesto estadístico:** sólo `campaign.py run`, que lanza una persona. Cada campaña c exige 5 % / (c·(c+1)) y se corrige por todas las
variantes probadas en la historia. Simulado con diez campañas seguidas y 500 historias sin ventaja: entre 0 y 0,4 % de falsos aprobados por campaña.
