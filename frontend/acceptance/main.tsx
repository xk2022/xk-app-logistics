import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import AcceptanceWorkspace from './AcceptanceWorkspace'
import '../src/styles.css'

createRoot(document.getElementById('root')!).render(<StrictMode><AcceptanceWorkspace /></StrictMode>)
