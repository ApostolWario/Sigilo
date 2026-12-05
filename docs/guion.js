/* Sigilo · interacciones mínimas
   Barra que se pega, menú en móvil, capturas que se alternan y aparición suave. */

(function () {
  "use strict";

  const quieto = window.matchMedia("(prefers-reduced-motion: reduce)").matches;

  /* ---------- Barra ---------- */
  const barra = document.getElementById("barra");
  const desplegar = document.getElementById("desplegar");

  if (barra) {
    const alDesplazar = () => {
      barra.classList.toggle("pegada", window.scrollY > 8);
    };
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

  /* ---------- Capturas de la portada ---------- */
  const pantalla = document.getElementById("pantalla");
  if (pantalla) {
    const fotos = Array.from(pantalla.querySelectorAll("img"));
    if (fotos.length > 1 && !quieto) {
      let actual = 0;
      let espera = null;

      const mostrar = (i) => {
        fotos[actual].classList.remove("activa");
        actual = i % fotos.length;
        fotos[actual].classList.add("activa");
      };

      const arrancar = () => {
        if (espera) return;
        espera = window.setInterval(() => mostrar(actual + 1), 4800);
      };
      const parar = () => {
        window.clearInterval(espera);
        espera = null;
      };

      arrancar();
      pantalla.addEventListener("pointerenter", parar);
      pantalla.addEventListener("pointerleave", arrancar);
      document.addEventListener("visibilitychange", () => {
        document.hidden ? parar() : arrancar();
      });
    }
  }

  /* ---------- Aparición al entrar en pantalla ---------- */
  const objetivos = document.querySelectorAll(
    ".cabeza, .pieza, .funcion, .paso, .entrega, .medida, .preguntas, .capturas figure"
  );

  if (!quieto && "IntersectionObserver" in window) {
    objetivos.forEach((el) => el.classList.add("sube"));

    const observador = new IntersectionObserver(
      (entradas) => {
        entradas.forEach((entrada) => {
          if (!entrada.isIntersecting) return;
          const el = entrada.target;
          const hermanos = Array.from(el.parentElement.children);
          const turno = Math.min(hermanos.indexOf(el), 6);
          el.style.transitionDelay = turno * 55 + "ms";
          el.classList.add("visto");
          observador.unobserve(el);
        });
      },
      { rootMargin: "0px 0px -8% 0px", threshold: 0.08 }
    );

    objetivos.forEach((el) => observador.observe(el));
  }
})();
