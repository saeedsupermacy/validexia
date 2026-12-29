import React, { useEffect, useRef } from 'react';

/** Enterprise-restrained motion (UI Phase 1): rAF-lerped tilt <=3deg,
 * magnetic CTA <=4px. Transform only; fully disabled for reduced motion. */
const reduced = () =>
  typeof window !== 'undefined' &&
  window.matchMedia('(prefers-reduced-motion: reduce)').matches;

export function Tilt({ children, className = '', max = 3 }: {
  children: React.ReactNode; className?: string; max?: number;
}) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const el = ref.current;
    if (!el || reduced()) return;
    let raf = 0; let tx = 0; let ty = 0; let cx = 0; let cy = 0;
    const loop = () => {
      cx += (tx - cx) * 0.12; cy += (ty - cy) * 0.12;
      el.style.transform = `perspective(1500px) rotateX(${cy.toFixed(3)}deg) rotateY(${cx.toFixed(3)}deg)`;
      if (Math.abs(tx - cx) > 0.001 || Math.abs(ty - cy) > 0.001) raf = requestAnimationFrame(loop);
    };
    const move = (e: MouseEvent) => {
      const r = el.getBoundingClientRect();
      tx = ((e.clientX - r.left) / r.width - 0.5) * 2 * max;
      ty = -((e.clientY - r.top) / r.height - 0.5) * 2 * max;
      el.style.setProperty('--glare-x', `${((e.clientX - r.left) / r.width) * 100}%`);
      el.style.setProperty('--glare-y', `${((e.clientY - r.top) / r.height) * 100}%`);
      cancelAnimationFrame(raf); raf = requestAnimationFrame(loop);
    };
    const leave = () => { tx = 0; ty = 0; cancelAnimationFrame(raf); raf = requestAnimationFrame(loop); };
    el.addEventListener('mousemove', move);
    el.addEventListener('mouseleave', leave);
    return () => { el.removeEventListener('mousemove', move); el.removeEventListener('mouseleave', leave); cancelAnimationFrame(raf); };
  }, [max]);
  return <div ref={ref} className={className} style={{ transformStyle: 'preserve-3d', willChange: 'transform' }}>{children}</div>;
}

export function Magnetic({ children }: { children: React.ReactNode }) {
  const ref = useRef<HTMLSpanElement>(null);
  useEffect(() => {
    const el = ref.current;
    if (!el || reduced()) return;
    const move = (e: MouseEvent) => {
      const r = el.getBoundingClientRect();
      const dx = Math.max(-4, Math.min(4, (e.clientX - (r.left + r.width / 2)) * 0.18));
      const dy = Math.max(-4, Math.min(4, (e.clientY - (r.top + r.height / 2)) * 0.18));
      el.style.transform = `translate(${dx}px, ${dy}px)`;
    };
    const leave = () => { el.style.transform = ''; };
    el.addEventListener('mousemove', move);
    el.addEventListener('mouseleave', leave);
    return () => { el.removeEventListener('mousemove', move); el.removeEventListener('mouseleave', leave); };
  }, []);
  return <span ref={ref} className="inline-flex transition-transform duration-200 ease-out">{children}</span>;
}
