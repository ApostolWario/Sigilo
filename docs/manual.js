/* Sigilo · manual
   Copiar bloques, resaltar el paso actual del índice y el menú en móvil. */

(function () {
  "use strict";

  /* ---------- Menú de la barra (igual que en la portada) ---------- */
  const barra = document.getElementById("barra");
  const desplegar = document.getElementById("desplegar");

  if (barra) {
    const alDesplazar = () => barra.classList.toggle("pegada", window.scrollY > 8);
    alDesplazar();
    window.addEventListener("scroll", alDesplazar, { passive: true });
  }
  if (barra && desplegar) {
    desplegar.addEventListener("click", () => {
      const abierta = barra.classList.toggle("abierta");
      desplegar.setAttribute("aria-expanded", abierta ? "true" : "false");
      desplegar.setAttribute("aria-label", abierta ? "Cerrar menú" : "Abrir menú");
    });
    barra.querySelectorAll(".nav a").forEach((enlace) => {
      enlace.addEventListener("click", () => {
        barra.classList.remove("abierta");
        desplegar.setAttribute("aria-expanded", "false");
      });
    });
  }

  /* ---------- Copiar bloques ---------- */
  document.querySelectorAll(".codigo").forEach((bloque) => {
    const boton = bloque.querySelector("button");
    const pre = bloque.querySelector("pre");
    if (!boton || !pre) return;

    boton.addEventListener("click", async () => {
      const texto = pre.innerText.replace(/\u00a0/g, " ");
      let copiado = false;
      try {
        await navigator.clipboard.writeText(texto);
        copiado = true;
      } catch (_) {
        const area = document.createElement("textarea");
        area.value = texto;
        area.setAttribute("readonly", "");
        area.style.position = "fixed";
        area.style.opacity = "0";
        document.body.appendChild(area);
        area.select();
        try { copiado = document.execCommand("copy"); } catch (_) { copiado = false; }
        document.body.removeChild(area);
      }
      const original = boton.dataset.original || boton.textContent;
      boton.dataset.original = original;
      boton.textContent = copiado ? "Copiado ✓" : "Copia a mano";
      boton.classList.toggle("hecho", copiado);
      window.setTimeout(() => {
        boton.textContent = original;
        boton.classList.remove("hecho");
      }, 1900);
    });
  });

  /* ---------- Índice que sigue la lectura ---------- */
  const enlaces = Array.from(document.querySelectorAll(".man__indice a"));
  const secciones = enlaces
    .map((a) => document.querySelector(a.getAttribute("href")))
    .filter(Boolean);

  if (secciones.length && "IntersectionObserver" in window) {
    const observador = new IntersectionObserver(
      (entradas) => {
        entradas.forEach((entrada) => {
          if (!entrada.isIntersecting) return;
          const id = "#" + entrada.target.id;
          enlaces.forEach((a) => a.classList.toggle("activo", a.getAttribute("href") === id));
        });
      },
      { rootMargin: "-96px 0px -70% 0px", threshold: 0 }
    );
    secciones.forEach((s) => observador.observe(s));
  }
})();
