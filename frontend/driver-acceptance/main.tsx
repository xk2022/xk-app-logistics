import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import DriverAcceptanceWorkspace from './DriverAcceptanceWorkspace'
import '../src/styles.css'
import '../src/driver005.css'

createRoot(document.getElementById('root')!).render(<StrictMode><DriverAcceptanceWorkspace /></StrictMode>)
