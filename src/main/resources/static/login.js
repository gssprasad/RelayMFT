const pass=document.querySelector('#pass'),reveal=document.querySelector('#reveal')
reveal.onclick=()=>{const show=pass.type==='password';pass.type=show?'text':'password';reveal.ariaLabel=show?'Hide password':'Show password';reveal.firstChild.src=show?'/icons/eye-off.svg':'/icons/eye.svg'}
for(let i=0;i<52;i++){
 const line=document.createElementNS('http://www.w3.org/2000/svg','path')
 line.setAttribute('d','M-10 '+(145+5*i)+' C220 '+(570-6*i)+' 430 '+(-170+11*i)+' 820 '+(225-3*i))
 line.setAttribute('stroke','url(#glow)');line.setAttribute('fill','none');line.setAttribute('opacity',.82-i*.012)
 document.querySelector('#wave').append(line)
}
